package registry

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

var zipBody = []byte("PK\x03\x04 not a real archive, Download never opens it")

func downloadStub(t *testing.T, status int, location string, body []byte) *httptest.Server {
	t.Helper()
	stub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/download" {
			http.NotFound(w, r)
			return
		}
		if slug := r.URL.Query().Get("slug"); slug != "code-review" {
			http.Error(w, "unexpected slug", http.StatusBadRequest)
			return
		}
		if namespace := r.URL.Query().Get("namespace"); namespace != "anthropic" {
			http.Error(w, "unexpected namespace", http.StatusBadRequest)
			return
		}
		if location != "" {
			http.Redirect(w, r, location, http.StatusFound)
			return
		}
		w.Header().Set("Content-Type", "application/zip")
		w.WriteHeader(status)
		_, _ = w.Write(body)
	}))
	t.Cleanup(stub.Close)
	return stub
}

func TestDownloadFollowsWhitelistedRedirect(t *testing.T) {
	zipStub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/zip")
		_, _ = w.Write(zipBody)
	}))
	t.Cleanup(zipStub.Close)
	apiStub := downloadStub(t, 0, zipStub.URL+"/skills/42/code-review/1.2.0.zip", nil)
	dir := t.TempDir()

	artifact, err := Download(context.Background(), apiStub.Client(), apiStub.URL, "anthropic",
		"code-review", []string{strings.TrimPrefix(zipStub.URL, "http://")}, int64(len(zipBody))+64, dir)
	if err != nil {
		t.Fatalf("Download: %v", err)
	}
	contents, err := os.ReadFile(artifact.Path)
	if err != nil {
		t.Fatalf("read artifact: %v", err)
	}
	if string(contents) != string(zipBody) {
		t.Fatalf("artifact bytes differ from served ZIP")
	}
	if filepath.Dir(artifact.Path) != dir {
		t.Fatalf("artifact written outside dir: %s", artifact.Path)
	}
	if artifact.Size != int64(len(zipBody)) {
		t.Fatalf("Size = %d, want %d", artifact.Size, len(zipBody))
	}
	digest := sha256.Sum256(zipBody)
	if artifact.SHA256 != hex.EncodeToString(digest[:]) {
		t.Fatalf("SHA256 = %s, want %s", artifact.SHA256, hex.EncodeToString(digest[:]))
	}
	// shortcut: Close cannot remove this package (repository.Artifact's dir is
	// unexported), so cleanup of Path belongs to the caller — pinned here.
	if err := artifact.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	if _, err := os.Stat(artifact.Path); err != nil {
		t.Fatalf("Close must not delete a registry artifact: %v", err)
	}
}

func TestDownloadRejectsForeignRedirect(t *testing.T) {
	evilStub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write(zipBody)
	}))
	t.Cleanup(evilStub.Close)
	apiStub := downloadStub(t, 0, evilStub.URL+"/skills/42/code-review/1.2.0.zip", nil)
	dir := t.TempDir()

	_, err := Download(context.Background(), apiStub.Client(), apiStub.URL, "anthropic", "code-review",
		[]string{"skillhub-1388575217.cos.accelerate.myqcloud.com"}, int64(len(zipBody))+64, dir)
	if !errors.Is(err, ErrForeignRedirect) {
		t.Fatalf("error = %v, want ErrForeignRedirect", err)
	}
	if ClassifyDownloadError(err) != "NOT_DOWNLOADABLE" {
		t.Fatalf("classification = %q, want NOT_DOWNLOADABLE", ClassifyDownloadError(err))
	}
	leftovers, readErr := os.ReadDir(dir)
	if readErr != nil {
		t.Fatalf("read dir: %v", readErr)
	}
	if len(leftovers) != 0 {
		t.Fatalf("partial files left behind: %v", leftovers)
	}
}

func TestDownloadEnforcesSizeBudget(t *testing.T) {
	apiStub := downloadStub(t, http.StatusOK, "", zipBody)
	dir := t.TempDir()

	_, err := Download(context.Background(), apiStub.Client(), apiStub.URL, "anthropic", "code-review",
		[]string{strings.TrimPrefix(apiStub.URL, "http://")}, int64(len(zipBody))-1, dir)
	if !errors.Is(err, ErrTooLarge) {
		t.Fatalf("error = %v, want ErrTooLarge", err)
	}
	if ClassifyDownloadError(err) != "NOT_DOWNLOADABLE" {
		t.Fatalf("classification = %q, want NOT_DOWNLOADABLE", ClassifyDownloadError(err))
	}
	leftovers, readErr := os.ReadDir(dir)
	if readErr != nil {
		t.Fatalf("read dir: %v", readErr)
	}
	if len(leftovers) != 0 {
		t.Fatalf("partial files left behind: %v", leftovers)
	}
}

func TestClassifyDownloadErrorStatuses(t *testing.T) {
	for _, row := range []struct {
		status int
		want   string
	}{
		{http.StatusPaymentRequired, "PAYWALLED"},
		{http.StatusForbidden, "PAYWALLED"},
		{http.StatusInternalServerError, "UPSTREAM_UNAVAILABLE"},
		{http.StatusBadGateway, "UPSTREAM_UNAVAILABLE"},
		{http.StatusServiceUnavailable, "UPSTREAM_UNAVAILABLE"},
		{http.StatusNotFound, "NOT_DOWNLOADABLE"},
	} {
		apiStub := downloadStub(t, row.status, "", []byte("blocked"))
		_, err := Download(context.Background(), apiStub.Client(), apiStub.URL, "anthropic",
			"code-review", []string{strings.TrimPrefix(apiStub.URL, "http://")}, 1<<20, t.TempDir())
		if err == nil {
			t.Fatalf("HTTP %d: expected an error", row.status)
		}
		if got := ClassifyDownloadError(err); got != row.want {
			t.Fatalf("HTTP %d classification = %q, want %q", row.status, got, row.want)
		}
	}
}

func TestClassifyDownloadErrorNetwork(t *testing.T) {
	deadStub := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	baseURL := deadStub.URL
	deadStub.Close()

	_, err := Download(context.Background(), &http.Client{}, baseURL, "anthropic", "code-review",
		[]string{"skillhub-1388575217.cos.accelerate.myqcloud.com"}, 1<<20, t.TempDir())
	if err == nil {
		t.Fatal("network failure expected an error")
	}
	if got := ClassifyDownloadError(err); got != "UPSTREAM_UNAVAILABLE" {
		t.Fatalf("network classification = %q, want UPSTREAM_UNAVAILABLE", got)
	}
}
