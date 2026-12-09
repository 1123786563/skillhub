package worker

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/iflytek/skillhub/github-sync-go/internal/controlplane"
)

// registryJavaStub fakes every control-plane endpoint ProcessRegistry calls.
type registryJavaStub struct {
	mu         sync.Mutex
	skip       func(slug string) bool
	checks     []string
	admissions []map[string]any
	reports    []map[string]any
	cursors    []int
	completion map[string]any
	failures   []map[string]any
}

func (fixture *registryJavaStub) handler(t *testing.T) http.Handler {
	return http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		fixture.mu.Lock()
		defer fixture.mu.Unlock()
		writer.Header().Set("Content-Type", "application/json")
		decode := func() map[string]any {
			var body map[string]any
			if err := json.NewDecoder(request.Body).Decode(&body); err != nil {
				t.Error(err)
			}
			return body
		}
		switch {
		case strings.HasSuffix(request.URL.Path, "/registry-skill-check"):
			skill, _ := decode()["registrySkill"].(map[string]any)
			slug, _ := skill["slug"].(string)
			fixture.checks = append(fixture.checks, slug)
			skip := false
			if fixture.skip != nil {
				skip = fixture.skip(slug)
			}
			_, _ = writer.Write([]byte(fmt.Sprintf(`{"registrySkip":%t}`, skip)))
		case strings.HasSuffix(request.URL.Path, "/package-admissions"):
			fixture.admissions = append(fixture.admissions, decode())
			_, _ = writer.Write([]byte(`{"admissionId":"admission-1"}`))
		case strings.HasSuffix(request.URL.Path, "/upload-authorizations"):
			decode()
			_, _ = writer.Write([]byte(`{"uploadId":"upload-1","method":"PUT","mode":"LOCAL_STREAM",` +
				`"uploadUrl":"/internal/github-sync/v1/uploads/upload-1/content","uploadTicket":"ticket",` +
				`"expiresAt":"` + time.Now().Add(time.Hour).Format(time.RFC3339) + `","maxBytes":1048576}`))
		case strings.HasSuffix(request.URL.Path, "/content"):
			writer.WriteHeader(http.StatusNoContent)
		case strings.HasSuffix(request.URL.Path, "/packages/report"):
			fixture.reports = append(fixture.reports, decode())
			_, _ = writer.Write([]byte(`{"ingestionId":"ingestion-1","status":"RECEIVED"}`))
		case strings.HasSuffix(request.URL.Path, "/registry-cursor"):
			body := decode()
			page, _ := body["cursorPage"].(float64)
			fixture.cursors = append(fixture.cursors, int(page))
			writer.WriteHeader(http.StatusNoContent)
		case strings.HasSuffix(request.URL.Path, "/complete"):
			fixture.completion = decode()
			if fixture.completion["coverage"] == "COMPLETE" {
				_, _ = writer.Write([]byte(`{"status":"ACQUISITION_COMPLETE"}`))
			} else {
				_, _ = writer.Write([]byte(`{"status":"RETRY_WAIT"}`))
			}
		case strings.HasSuffix(request.URL.Path, "/fail"):
			fixture.failures = append(fixture.failures, decode())
			_, _ = writer.Write([]byte(`{"status":"RETRY_WAIT","retryAt":"` +
				time.Now().Add(time.Minute).Format(time.RFC3339) + `"}`))
		default:
			t.Errorf("unexpected control-plane request %s", request.URL.Path)
			writer.WriteHeader(http.StatusNotFound)
		}
	})
}

// registryUpstreamStub fakes the public catalog and its download endpoint.
type registryUpstreamStub struct {
	mu        sync.Mutex
	pages     map[int]string
	paywalled map[string]bool
	archive   []byte
	listPages []int
	downloads []string
	// downloadNamespaces records the namespace query per download so tests can
	// pin the handle-vs-canonical-name contract.
	downloadNamespaces []string
	hits               []time.Time
}

func (fixture *registryUpstreamStub) handler(t *testing.T) http.Handler {
	return http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		fixture.mu.Lock()
		defer fixture.mu.Unlock()
		fixture.hits = append(fixture.hits, time.Now())
		switch {
		case request.URL.Path == "/api/skills":
			page, _ := strconv.Atoi(request.URL.Query().Get("page"))
			fixture.listPages = append(fixture.listPages, page)
			writer.Header().Set("Content-Type", "application/json")
			_, _ = writer.Write([]byte(fixture.pages[page]))
		case request.URL.Path == "/api/v1/download":
			slug := request.URL.Query().Get("slug")
			fixture.downloads = append(fixture.downloads, slug)
			fixture.downloadNamespaces = append(fixture.downloadNamespaces,
				request.URL.Query().Get("namespace"))
			if fixture.paywalled[slug] {
				writer.WriteHeader(http.StatusPaymentRequired)
				return
			}
			writer.Header().Set("Content-Type", "application/zip")
			_, _ = writer.Write(fixture.archive)
		default:
			t.Errorf("unexpected upstream request %s", request.URL.Path)
			writer.WriteHeader(http.StatusNotFound)
		}
	})
}

func registryPageBody(total int, slugs ...string) string {
	records := make([]string, 0, len(slugs))
	for _, slug := range slugs {
		records = append(records, fmt.Sprintf(
			`{"namespace":{"canonicalName":"@anthropic/team","handle":"anthropic"},"slug":%q,"name":"Skill","version":"1.2.0"}`, slug))
	}
	return fmt.Sprintf(`{"code":0,"data":{"skills":[%s],"total":%d}}`,
		strings.Join(records, ","), total)
}

func registryTask(baseURL string, pageFrom, pageTo, cursorPage int) *controlplane.ClaimedTask {
	return &controlplane.ClaimedTask{
		TaskID: "registry-task", Kind: "REGISTRY_SYNC",
		Lease:          controlplane.LeaseProof{Generation: 1, Token: strings.Repeat("a", 64)},
		LeaseExpiresAt: time.Now().Add(5 * time.Minute),
		Registry: &controlplane.RegistryTaskPayload{BaseURL: baseURL, PageFrom: pageFrom,
			PageTo: pageTo, PageSize: 50, CursorPage: cursorPage},
		MaxPackageBytes: 1 << 20, MaxUploadBytes: 1 << 20,
	}
}

func runRegistryProcess(t *testing.T, java http.Handler, task *controlplane.ClaimedTask,
	upstreamURL string, interval time.Duration) error {
	t.Helper()
	server := httptest.NewServer(java)
	defer server.Close()
	control, err := controlplane.NewClient(server.URL, strings.Repeat("t", 32))
	if err != nil {
		t.Fatal(err)
	}
	host := strings.TrimPrefix(upstreamURL, "http://")
	return ProcessRegistry(context.Background(), control, task, RegistryLimits{
		TempRoot: t.TempDir(), MinRequestInterval: interval,
		AllowedHosts: []string{host}, DownloadAllowedHosts: []string{host},
	})
}

func TestExecuteRegistrySkipsUnchangedSkills(t *testing.T) {
	upstream := &registryUpstreamStub{pages: map[int]string{
		1: registryPageBody(2, "code-review", "doc-writer")}}
	upstreamServer := httptest.NewServer(upstream.handler(t))
	defer upstreamServer.Close()
	java := &registryJavaStub{skip: func(string) bool { return true }}
	task := registryTask(upstreamServer.URL, 1, 1, 1)
	if err := runRegistryProcess(t, java.handler(t), task, upstreamServer.URL, 0); err != nil {
		t.Fatal(err)
	}
	if len(upstream.downloads) != 0 {
		t.Fatalf("unchanged skills must not be downloaded: %v", upstream.downloads)
	}
	if len(java.checks) != 2 || java.checks[0] != "code-review" || java.checks[1] != "doc-writer" {
		t.Fatalf("every catalog entry must be diffed: %v", java.checks)
	}
	if java.completion["coverage"] != "COMPLETE" {
		t.Fatalf("all-skip scan must complete: %v", java.completion)
	}
}

func TestExecuteRegistryDeliversChangedSkill(t *testing.T) {
	archive := []byte("PK-fixture-archive")
	digest := sha256.Sum256(archive)
	upstream := &registryUpstreamStub{pages: map[int]string{
		1: registryPageBody(7, "code-review")}, archive: archive}
	upstreamServer := httptest.NewServer(upstream.handler(t))
	defer upstreamServer.Close()
	java := &registryJavaStub{}
	task := registryTask(upstreamServer.URL, 1, 1, 1)
	if err := runRegistryProcess(t, java.handler(t), task, upstreamServer.URL, 0); err != nil {
		t.Fatal(err)
	}
	if len(java.admissions) != 1 {
		t.Fatalf("changed skill must be admitted once: %+v", java.admissions)
	}
	if commitSha, _ := java.admissions[0]["commitSha"].(string); commitSha != hex.EncodeToString(digest[:])[:40] {
		t.Fatalf("admission commitSha must be the artifact SHA-256 prefix: %v", java.admissions[0]["commitSha"])
	}
	if java.admissions[0]["skillPath"] != "code-review" {
		t.Fatalf("admission skillPath must be the slug: %v", java.admissions[0]["skillPath"])
	}
	if len(java.reports) != 1 || java.reports[0]["sourceVersion"] != "1.2.0" {
		t.Fatalf("package report must carry the upstream version: %+v", java.reports)
	}
	// The download endpoint expects the namespace handle; the canonical name
	// gets rejected with 400 upstream.
	if len(upstream.downloadNamespaces) != 1 || upstream.downloadNamespaces[0] != "anthropic" {
		t.Fatalf("download must use the namespace handle: %v", upstream.downloadNamespaces)
	}
	if java.completion["coverage"] != "COMPLETE" || java.completion["pathCheckpoint"] != "1" ||
		java.completion["upstreamTotal"] != float64(7) {
		t.Fatalf("unexpected completion: %v", java.completion)
	}
}

func TestExecuteRegistryFallsBackToCanonicalNameWithoutHandle(t *testing.T) {
	upstream := &registryUpstreamStub{pages: map[int]string{
		1: `{"code":0,"data":{"skills":[{"namespace":{"canonicalName":"anthropic"},"slug":"code-review",` +
			`"name":"Skill","version":"1.2.0"}],"total":1}}`},
		archive: []byte("PK-x")}
	upstreamServer := httptest.NewServer(upstream.handler(t))
	defer upstreamServer.Close()
	task := registryTask(upstreamServer.URL, 1, 1, 1)
	if err := runRegistryProcess(t, (&registryJavaStub{}).handler(t), task, upstreamServer.URL, 0); err != nil {
		t.Fatal(err)
	}
	if len(upstream.downloadNamespaces) != 1 || upstream.downloadNamespaces[0] != "anthropic" {
		t.Fatalf("missing handle must fall back to the canonical name: %v", upstream.downloadNamespaces)
	}
}

func TestExecuteRegistryPersistsCursor(t *testing.T) {
	upstream := &registryUpstreamStub{pages: map[int]string{
		1: registryPageBody(3, "a"), 2: registryPageBody(3, "b"), 3: registryPageBody(3, "c")}}
	upstreamServer := httptest.NewServer(upstream.handler(t))
	defer upstreamServer.Close()
	java := &registryJavaStub{skip: func(string) bool { return true }}
	if err := runRegistryProcess(t, java.handler(t), registryTask(upstreamServer.URL, 1, 3, 1),
		upstreamServer.URL, 0); err != nil {
		t.Fatal(err)
	}
	if len(java.cursors) != 3 || java.cursors[0] != 1 || java.cursors[1] != 2 || java.cursors[2] != 3 {
		t.Fatalf("every finished page must persist its cursor: %v", java.cursors)
	}

	resumed := &registryJavaStub{skip: func(string) bool { return true }}
	if err := runRegistryProcess(t, resumed.handler(t), registryTask(upstreamServer.URL, 1, 3, 2),
		upstreamServer.URL, 0); err != nil {
		t.Fatal(err)
	}
	if len(upstream.listPages) != 5 || upstream.listPages[3] != 2 || upstream.listPages[4] != 3 {
		t.Fatalf("a resumed claim must scan only the remaining pages: %v", upstream.listPages)
	}
	if len(resumed.cursors) != 2 || resumed.cursors[0] != 2 || resumed.cursors[1] != 3 {
		t.Fatalf("resumed scan must persist only new cursors: %v", resumed.cursors)
	}
	if resumed.completion["pathCheckpoint"] != "3" {
		t.Fatalf("completion checkpoint must be the last finished page: %v", resumed.completion)
	}
}

func TestExecuteRegistryRateLimitsUpstreamCalls(t *testing.T) {
	upstream := &registryUpstreamStub{pages: map[int]string{
		1: registryPageBody(2, "a", "b")}, archive: []byte("zip")}
	upstreamServer := httptest.NewServer(upstream.handler(t))
	defer upstreamServer.Close()
	java := &registryJavaStub{}
	task := registryTask(upstreamServer.URL, 1, 1, 1)
	if err := runRegistryProcess(t, java.handler(t), task, upstreamServer.URL, 30*time.Millisecond); err != nil {
		t.Fatal(err)
	}
	if len(upstream.hits) != 3 {
		t.Fatalf("expected one list and two download calls: %d", len(upstream.hits))
	}
	// Tolerate scheduling jitter: the configured interval may shrink by half.
	for index := 1; index < len(upstream.hits); index++ {
		if gap := upstream.hits[index].Sub(upstream.hits[index-1]); gap < 15*time.Millisecond {
			t.Fatalf("upstream calls %d and %d only %v apart", index-1, index, gap)
		}
	}
}

func TestExecuteRegistryContinuesAfterPaywalledSkill(t *testing.T) {
	upstream := &registryUpstreamStub{pages: map[int]string{
		1: registryPageBody(2, "paid-skill", "free-skill")}, archive: []byte("zip"),
		paywalled: map[string]bool{"paid-skill": true}}
	upstreamServer := httptest.NewServer(upstream.handler(t))
	defer upstreamServer.Close()
	java := &registryJavaStub{}
	task := registryTask(upstreamServer.URL, 1, 1, 1)
	if err := runRegistryProcess(t, java.handler(t), task, upstreamServer.URL, 0); err != nil {
		t.Fatal(err)
	}
	if len(upstream.downloads) != 2 || upstream.downloads[0] != "paid-skill" ||
		upstream.downloads[1] != "free-skill" {
		t.Fatalf("the batch must continue past a paywalled skill: %v", upstream.downloads)
	}
	if len(java.reports) != 1 || java.reports[0]["skillPath"] != "free-skill" {
		t.Fatalf("only the payable skill is delivered: %+v", java.reports)
	}
	// R10: the window was fully walked, so the batch completes even with a deferred
	// skill. An INCOMPLETE report would restart this window forever: RETRY_WAIT counts
	// as in-progress, so no new round could ever be scheduled (livelock).
	if java.completion["coverage"] != "COMPLETE" || java.completion["pathCheckpoint"] != "1" {
		t.Fatalf("a fully walked window must complete despite the deferral: %v", java.completion)
	}
}

// TestExecuteRegistryCompletesWhenLastPageSkillDefers is the livelock regression: a
// permanent 402 on the final page of a multi-page window must not force the batch back
// to RETRY_WAIT reclaiming the same cursor. Coverage COMPLETE is what Java maps to
// ACQUISITION_COMPLETE, letting RegistryScanSchedulerTask schedule the next round
// (countInProgress only counts PENDING/LEASED/RETRY_WAIT); the deferred skill is
// re-admitted there because its check finds no delivered ingestion.
func TestExecuteRegistryCompletesWhenLastPageSkillDefers(t *testing.T) {
	upstream := &registryUpstreamStub{pages: map[int]string{
		1: registryPageBody(4, "a"),
		2: registryPageBody(4, "paid-skill", "z")}, archive: []byte("zip"),
		paywalled: map[string]bool{"paid-skill": true}}
	upstreamServer := httptest.NewServer(upstream.handler(t))
	defer upstreamServer.Close()
	java := &registryJavaStub{}
	if err := runRegistryProcess(t, java.handler(t), registryTask(upstreamServer.URL, 1, 2, 1),
		upstreamServer.URL, 0); err != nil {
		t.Fatal(err)
	}
	if len(upstream.downloads) != 3 || upstream.downloads[0] != "a" ||
		upstream.downloads[1] != "paid-skill" || upstream.downloads[2] != "z" {
		t.Fatalf("the batch must keep walking the window past the 402: %v", upstream.downloads)
	}
	if len(java.cursors) != 2 || java.cursors[0] != 1 || java.cursors[1] != 2 {
		t.Fatalf("every finished page must persist its cursor: %v", java.cursors)
	}
	if java.completion["coverage"] != "COMPLETE" || java.completion["pathCheckpoint"] != "2" ||
		java.completion["upstreamTotal"] != float64(4) {
		t.Fatalf("a permanent 402 on the final page must still complete: %v", java.completion)
	}
}

func TestExecuteRegistryFailsUpstreamUnavailable(t *testing.T) {
	upstreamServer := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		writer.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer upstreamServer.Close()
	java := &registryJavaStub{}
	server := httptest.NewServer(java.handler(t))
	defer server.Close()
	control, err := controlplane.NewClient(server.URL, strings.Repeat("t", 32))
	if err != nil {
		t.Fatal(err)
	}
	task := registryTask(upstreamServer.URL, 1, 1, 1)
	if err := ExecuteRegistry(context.Background(), control, task, RegistryLimits{
		TempRoot: t.TempDir(), AllowedHosts: []string{strings.TrimPrefix(upstreamServer.URL, "http://")},
		DownloadAllowedHosts: []string{"storage.example.com"}}); err == nil {
		t.Fatal("an unavailable catalog must fail the task")
	}
	if len(java.failures) != 1 || java.failures[0]["reason"] != "UPSTREAM_UNAVAILABLE" {
		t.Fatalf("upstream outage must fail with a short retry: %+v", java.failures)
	}
	if len(java.cursors) != 0 || java.completion != nil {
		t.Fatalf("an aborted scan must not persist progress: cursors=%v completion=%v",
			java.cursors, java.completion)
	}
}
