package worker

import (
	"context"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/iflytek/skillhub/github-sync-go/internal/controlplane"
)

// This test is compiled and launched as a separate OS process by the Java
// PostgreSQL interop test. The upstream registry is a Java-side HTTP stub;
// the control plane is the real Java application. It drives the production
// ExecuteRegistry path, not a re-implementation of the scan flow.
func TestInteropProcessRegistrySync(t *testing.T) {
	if os.Getenv("SKILLHUB_INTEROP_REGISTRY") != "1" {
		t.Skip("requires a Java registry sync interop fixture")
	}
	control, err := controlplane.NewClient(os.Getenv("SKILLHUB_INTEROP_JAVA_URL"),
		os.Getenv("SKILLHUB_INTEROP_SERVICE_TOKEN"))
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 120*time.Second)
	defer cancel()
	if os.Getenv("SKILLHUB_INTEROP_REGISTRY_NO_CAPABILITY") == "1" {
		// A worker that cannot serve the registry lifecycle must not lease it.
		limited, err := control.ClaimWithCapabilities(ctx, "interop-registry-nocap",
			"REGISTRY_SYNC", []string{controlplane.PlatformPauseCapability})
		if err != nil {
			t.Fatal(err)
		}
		if limited != nil {
			t.Fatal("Java leased a registry task to a worker without registry-sync/v1")
		}
		fmt.Println("NO_CAPABILITY_CLAIM_EMPTY")
	}
	task, err := control.ClaimWithCapabilities(ctx, "interop-registry-worker",
		"REGISTRY_SYNC", supportedCapabilities())
	if err != nil {
		t.Fatal(err)
	}
	if task == nil || task.TaskID != os.Getenv("SKILLHUB_INTEROP_TASK_ID") ||
		task.Registry == nil || task.MaxPackageBytes < 1 {
		t.Fatalf("Java did not lease the expected registry task: %+v", task)
	}
	tempRoot := os.Getenv("SKILLHUB_INTEROP_REGISTRY_TEMP_ROOT")
	if tempRoot == "" {
		tempRoot = t.TempDir()
	}
	limits := RegistryLimits{
		TempRoot:             tempRoot,
		AllowedHosts:         csvInteropEnv("SKILLHUB_INTEROP_REGISTRY_ALLOWED_HOSTS"),
		DownloadAllowedHosts: csvInteropEnv("SKILLHUB_INTEROP_REGISTRY_DOWNLOAD_ALLOWED_HOSTS"),
	}
	if len(limits.AllowedHosts) == 0 || len(limits.DownloadAllowedHosts) == 0 {
		t.Fatal("missing registry interop host allowlists")
	}
	if err := ExecuteRegistry(ctx, control, task, limits); err != nil {
		t.Fatal(err)
	}
	fmt.Println("PASS")
}

func csvInteropEnv(name string) []string {
	var values []string
	for _, entry := range strings.Split(os.Getenv(name), ",") {
		if entry = strings.TrimSpace(entry); entry != "" {
			values = append(values, entry)
		}
	}
	return values
}
