package main

import (
	"strings"
	"testing"
	"time"
)

func TestLoadConfigBoundsRepositoryWorkersByTotalWorkspace(t *testing.T) {
	t.Setenv("SKILLHUB_GITHUB_SYNC_JAVA_URL", "http://127.0.0.1:8080/internal/github-sync/v1")
	t.Setenv("SKILLHUB_GITHUB_SYNC_SERVICE_TOKEN", strings.Repeat("t", 32))
	t.Setenv("SKILLHUB_GITHUB_SYNC_TEMP_ROOT", t.TempDir())
	t.Setenv("SKILLHUB_GITHUB_SYNC_MAX_WORKSPACE_BYTES", "33554432")
	t.Setenv("SKILLHUB_GITHUB_SYNC_TOTAL_WORKSPACE_BYTES", "67108864")
	t.Setenv("SKILLHUB_GITHUB_SYNC_MIN_FREE_BYTES", "8388608")
	t.Setenv("SKILLHUB_GITHUB_SYNC_REPOSITORY_WORKERS", "2")

	settings, err := loadConfig()
	if err != nil || settings.Pool.RepositoryWorkers != 2 {
		t.Fatalf("two workers within the total budget should start: workers=%d, err=%v",
			settings.Pool.RepositoryWorkers, err)
	}

	t.Setenv("SKILLHUB_GITHUB_SYNC_REPOSITORY_WORKERS", "3")
	if _, err := loadConfig(); err == nil {
		t.Fatal("workers exceeding the total workspace budget must be rejected")
	}
}

func TestLoadConfigParsesRegistryPoolSettings(t *testing.T) {
	base := func(t *testing.T) {
		t.Helper()
		t.Setenv("SKILLHUB_GITHUB_SYNC_JAVA_URL", "http://127.0.0.1:8080/internal/github-sync/v1")
		t.Setenv("SKILLHUB_GITHUB_SYNC_SERVICE_TOKEN", strings.Repeat("t", 32))
		t.Setenv("SKILLHUB_GITHUB_SYNC_TEMP_ROOT", t.TempDir())
		t.Setenv("SKILLHUB_GITHUB_SYNC_MAX_WORKSPACE_BYTES", "33554432")
		t.Setenv("SKILLHUB_GITHUB_SYNC_TOTAL_WORKSPACE_BYTES", "67108864")
		t.Setenv("SKILLHUB_GITHUB_SYNC_MIN_FREE_BYTES", "8388608")
	}
	base(t)
	settings, err := loadConfig()
	if err != nil {
		t.Fatal(err)
	}
	if settings.Pool.RegistryWorkers != 1 || settings.Pool.Registry.MinRequestInterval != 500*time.Millisecond ||
		len(settings.Pool.Registry.AllowedHosts) != 1 || settings.Pool.Registry.AllowedHosts[0] != "api.skillhub.cn" ||
		len(settings.Pool.Registry.DownloadAllowedHosts) != 1 ||
		settings.Pool.Registry.DownloadAllowedHosts[0] != "skillhub-1388575217.cos.accelerate.myqcloud.com" {
		t.Fatalf("registry defaults not applied: %+v", settings.Pool.Registry)
	}

	t.Setenv("SKILLHUB_GITHUB_SYNC_REGISTRY_MIN_REQUEST_INTERVAL", "-1s")
	if _, err := loadConfig(); err == nil {
		t.Fatal("a negative registry request interval must be rejected")
	}
	t.Setenv("SKILLHUB_GITHUB_SYNC_REGISTRY_MIN_REQUEST_INTERVAL", "250ms")
	t.Setenv("SKILLHUB_GITHUB_SYNC_REGISTRY_ALLOWED_HOSTS", " api.example.com , api.example.org ")
	t.Setenv("SKILLHUB_GITHUB_SYNC_REGISTRY_DOWNLOAD_ALLOWED_HOSTS", "storage.example.com:8443")
	settings, err = loadConfig()
	if err != nil {
		t.Fatal(err)
	}
	if settings.Pool.Registry.MinRequestInterval != 250*time.Millisecond ||
		len(settings.Pool.Registry.AllowedHosts) != 2 ||
		settings.Pool.Registry.AllowedHosts[1] != "api.example.org" ||
		settings.Pool.Registry.DownloadAllowedHosts[0] != "storage.example.com:8443" {
		t.Fatalf("registry overrides not applied: %+v", settings.Pool.Registry)
	}
}
