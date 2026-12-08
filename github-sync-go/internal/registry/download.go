package registry

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"

	"github.com/iflytek/skillhub/github-sync-go/internal/repository"
)

var (
	// ErrTooLarge marks a package body that exceeded the caller's byte budget.
	ErrTooLarge = errors.New("registry package exceeds the download size budget")
	// ErrForeignRedirect marks a redirect outside the allowlist — a
	// misconfigured or hostile upstream, logged distinctly and never retried.
	ErrForeignRedirect = errors.New("registry download redirected outside the host allowlist")
)

// httpStatusError carries the final response status of a failed download.
type httpStatusError struct{ status int }

func (e *httpStatusError) Error() string {
	return fmt.Sprintf("registry download returned HTTP %d", e.status)
}

// Download fetches the installation ZIP for one catalog entry from
// {baseURL}/api/v1/download, following the 302 to the storage host. baseURL
// must already have passed the API allowlist (FetchPage enforces it before
// any download in the same scan); every redirect hop is validated against
// downloadAllowedHosts here. The ZIP is streamed into a fresh temp file under
// dir and hashed while copying. On success the caller owns removing
// artifact.Path: repository.Artifact's Close cannot see this package's file.
func Download(ctx context.Context, client *http.Client, baseURL, namespace, slug string,
	downloadAllowedHosts []string, maxBytes int64, dir string) (*repository.Artifact, error) {
	parsed, err := url.Parse(baseURL)
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" ||
		parsed.User != nil || parsed.RawQuery != "" || parsed.Fragment != "" || client == nil {
		return nil, errors.New("invalid registry download request")
	}
	if namespace == "" || slug == "" || maxBytes < 1 || len(downloadAllowedHosts) == 0 {
		return nil, errors.New("invalid registry download request")
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	query := url.Values{}
	query.Set("slug", slug)
	query.Set("namespace", namespace)
	request, err := http.NewRequestWithContext(ctx, http.MethodGet,
		strings.TrimRight(baseURL, "/")+"/api/v1/download?"+query.Encode(), nil)
	if err != nil {
		return nil, err
	}
	apiHost := parsed.Host
	fenced := *client
	fenced.CheckRedirect = func(request *http.Request, previous []*http.Request) error {
		if len(previous) >= 4 {
			return errors.New("registry download redirect chain too long")
		}
		if request.URL.Host != apiHost && !hostAllowed(request.URL.Host, downloadAllowedHosts) {
			return fmt.Errorf("%w: %q", ErrForeignRedirect, request.URL.Host)
		}
		return nil
	}
	response, err := fenced.Do(request)
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return nil, &httpStatusError{status: response.StatusCode}
	}
	file, err := os.CreateTemp(dir, "skillhub-registry-package-*.zip")
	if err != nil {
		return nil, err
	}
	tempPath := file.Name()
	// Reading one byte past the budget aborts oversized bodies mid-stream.
	digest := sha256.New()
	written, copyErr := io.Copy(io.MultiWriter(file, digest), io.LimitReader(response.Body, maxBytes+1))
	closeErr := file.Close()
	if copyErr == nil {
		copyErr = closeErr
	}
	if written > maxBytes && copyErr == nil {
		copyErr = fmt.Errorf("registry package exceeds %d bytes: %w", maxBytes, ErrTooLarge)
	}
	if copyErr != nil {
		_ = os.Remove(tempPath)
		return nil, copyErr
	}
	return &repository.Artifact{
		Path:   tempPath,
		Size:   written,
		SHA256: hex.EncodeToString(digest.Sum(nil)),
	}, nil
}

// ClassifyDownloadError maps a Download failure onto the Java-side deferral
// reasons: 402/403 → PAYWALLED; 5xx and network failures →
// UPSTREAM_UNAVAILABLE; everything else, including ErrTooLarge and
// ErrForeignRedirect, → NOT_DOWNLOADABLE.
func ClassifyDownloadError(err error) string {
	var statusErr *httpStatusError
	if errors.As(err, &statusErr) {
		switch {
		case statusErr.status == http.StatusPaymentRequired || statusErr.status == http.StatusForbidden:
			return "PAYWALLED"
		case statusErr.status >= http.StatusInternalServerError:
			return "UPSTREAM_UNAVAILABLE"
		default:
			return "NOT_DOWNLOADABLE"
		}
	}
	var urlErr *url.Error
	// ErrForeignRedirect also arrives wrapped in *url.Error but is a policy
	// rejection, not an availability problem.
	if errors.As(err, &urlErr) && !errors.Is(err, ErrForeignRedirect) {
		return "UPSTREAM_UNAVAILABLE"
	}
	return "NOT_DOWNLOADABLE"
}
