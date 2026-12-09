package worker

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"time"

	"github.com/iflytek/skillhub/github-sync-go/internal/controlplane"
	"github.com/iflytek/skillhub/github-sync-go/internal/registry"
)

type RegistryLimits struct {
	TempRoot             string
	MinRequestInterval   time.Duration
	MaxPackageBytes      int64
	AllowedHosts         []string
	DownloadAllowedHosts []string
	AllowedS3Hosts       []string
}

var errRegistryBackpressure = errors.New("registry package admission paused")

// ExecuteRegistry renews the Java lease while the scan runs and reports any
// abort through the shared failure path.
func ExecuteRegistry(ctx context.Context, control *controlplane.Client,
	task *controlplane.ClaimedTask, limits RegistryLimits) error {
	if task == nil || task.Kind != "REGISTRY_SYNC" || task.LeaseExpiresAt.IsZero() {
		return errors.New("invalid leased registry task")
	}
	return executeLeasedTask(ctx, control, task, func(workContext context.Context) error {
		return ProcessRegistry(workContext, control, task, limits)
	})
}

// ProcessRegistry walks the claim's page window, downloading only catalog
// entries the Java baseline diff flagged as changed. All progress lives in
// Java: one cursor report per finished page and one completion carrying the
// last finished page. A fully walked window always completes (ruling R10),
// even with deferred skills: an INCOMPLETE report would restart the same
// window forever because RETRY_WAIT counts as in-progress and no new round
// is ever scheduled. Each deferred skill is re-admitted by the next round's
// skill check, which requires a delivered ingestion to skip.
func ProcessRegistry(ctx context.Context, control *controlplane.Client,
	task *controlplane.ClaimedTask, limits RegistryLimits) error {
	if task == nil || task.Kind != "REGISTRY_SYNC" || task.Registry == nil || control == nil ||
		task.MaxPackageBytes < 1 || limits.MinRequestInterval < 0 || limits.TempRoot == "" ||
		len(limits.DownloadAllowedHosts) == 0 {
		return errors.New("invalid registry task or worker limits")
	}
	window := task.Registry
	maxBytes := task.MaxPackageBytes
	if limits.MaxPackageBytes > 0 && limits.MaxPackageBytes < maxBytes {
		maxBytes = limits.MaxPackageBytes
	}
	upstream := &http.Client{
		// Downloads stream whole packages; the generous timeout mirrors the
		// upload client rather than the small JSON call budget.
		Timeout: 10 * time.Minute,
		Transport: &http.Transport{Proxy: http.ProxyFromEnvironment,
			MaxIdleConnsPerHost: 4, ResponseHeaderTimeout: 20 * time.Second},
	}
	var lastUpstream time.Time
	throttle := func() {
		if !lastUpstream.IsZero() {
			if wait := limits.MinRequestInterval - time.Since(lastUpstream); wait > 0 {
				pause(ctx, wait)
			}
		}
		lastUpstream = time.Now()
	}
	delivered := 0
	deferred := 0
	upstreamTotal := 0
	lastFinishedPage := 0
	for page := window.CursorPage; page <= window.PageTo; page++ {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		throttle()
		skills, total, err := registry.FetchPage(ctx, upstream, window.BaseURL,
			page, window.PageSize, limits.AllowedHosts)
		if err != nil {
			return fmt.Errorf("registry page %d: %w", page, err)
		}
		upstreamTotal = total
		for _, skill := range skills {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			skip, err := control.CheckRegistrySkill(ctx, task.TaskID, task.Lease, skill)
			if err != nil {
				return err
			}
			if skip {
				continue
			}
			failed, err := processRegistrySkill(ctx, control, task, limits, upstream,
				skill, maxBytes, throttle)
			if errors.Is(err, errRegistryBackpressure) {
				if lastFinishedPage < 1 {
					return err
				}
				// Java's registry completion has no deferral reason field; the
				// retry schedule alone carries the backpressure cooldown.
				slog.Info("Registry scan window deferred", "task", task.TaskID,
					"delivered", delivered, "deferred", deferred)
				return control.CompleteRegistry(ctx, task.TaskID, task.Lease,
					lastFinishedPage, false, time.Now().Add(15*time.Minute), upstreamTotal)
			}
			if err != nil {
				return err
			}
			if failed {
				deferred++
			} else {
				delivered++
			}
		}
		if err := control.ReportRegistryCursor(ctx, task.TaskID, task.Lease, page); err != nil {
			return err
		}
		lastFinishedPage = page
	}
	slog.Info("Registry scan window finished", "task", task.TaskID,
		"delivered", delivered, "deferred", deferred)
	return control.CompleteRegistry(ctx, task.TaskID, task.Lease,
		lastFinishedPage, true, time.Time{}, upstreamTotal)
}

// processRegistrySkill acquires and delivers one changed catalog entry. A
// true return means the skill failed in a way that defers only itself
// (PAYWALLED, NOT_DOWNLOADABLE, delivery failure); the window keeps walking
// and completes (R10), so the Warn line is the only ops signal that this
// skill waits for the next round's re-admission.
func processRegistrySkill(ctx context.Context, control *controlplane.Client,
	task *controlplane.ClaimedTask, limits RegistryLimits, upstream *http.Client,
	skill controlplane.RegistrySkill, maxBytes int64, throttle func()) (bool, error) {
	downloadDir, err := os.MkdirTemp(limits.TempRoot, "skillhub-registry-package-")
	if err != nil {
		return false, err
	}
	// registry.Download leaves the caller owning the artifact file; removing
	// the fresh private directory also removes the package.
	defer os.RemoveAll(downloadDir)
	// The download endpoint expects the namespace handle; canonical names get
	// rejected with 400. Fall back to the canonical name for robustness.
	downloadNamespace := skill.Handle
	if downloadNamespace == "" {
		downloadNamespace = skill.Namespace
	}
	throttle()
	artifact, err := registry.Download(ctx, upstream, task.Registry.BaseURL, downloadNamespace,
		skill.Slug, limits.DownloadAllowedHosts, maxBytes, downloadDir)
	if err != nil {
		if ctx.Err() != nil {
			return false, ctx.Err()
		}
		if registry.ClassifyDownloadError(err) == "UPSTREAM_UNAVAILABLE" {
			return false, err
		}
		slog.Warn("Registry skill deferred", "slug", skill.Slug,
			"classification", registry.ClassifyDownloadError(err))
		return true, nil
	}
	// The registry has no commit identity; the artifact digest is the sentinel.
	commitSHA := artifact.SHA256[:40]
	admission, err := control.AdmitPackage(ctx, task.TaskID, task.Lease, commitSHA, skill.Slug)
	if err != nil {
		var apiError *controlplane.APIError
		if errors.As(err, &apiError) && apiError.Code == "BACKPRESSURE_ACTIVE" {
			return false, errRegistryBackpressure
		}
		return false, err
	}
	if err := deliverPackage(ctx, control, task, admission, commitSHA, skill.Slug,
		artifact, limits.AllowedS3Hosts, nil, skill.Version); err != nil {
		if ctx.Err() != nil {
			return false, ctx.Err()
		}
		slog.Warn("Registry skill deferred", "slug", skill.Slug,
			"classification", "DELIVERY_FAILED")
		return true, nil
	}
	return false, nil
}
