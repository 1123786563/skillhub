package controlplane

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func registryTestServer(t *testing.T, handler http.HandlerFunc) *Client {
	t.Helper()
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	client, err := NewClient(server.URL+"/internal/github-sync/v1", strings.Repeat("t", 32))
	if err != nil {
		t.Fatal(err)
	}
	return client
}

const registryClaimBody = `{
  "taskId": "5e0e6f7a-1111-4bbb-8ccc-000000000001",
  "kind": "REGISTRY_SYNC",
  "sourceId": 7,
  "lease": {"generation": 3, "token": "lease-token"},
  "leaseExpiresAt": "2027-01-01T00:00:00Z",
  "registry": {"baseUrl": "https://api.example.com/v1/skills", "pageFrom": 1, "pageTo": 40, "pageSize": 100}
}`

func decodeJSONBody(t *testing.T, request *http.Request) map[string]any {
	t.Helper()
	contents, err := io.ReadAll(request.Body)
	if err != nil {
		t.Fatalf("read request body: %v", err)
	}
	var decoded map[string]any
	if err := json.Unmarshal(contents, &decoded); err != nil {
		t.Fatalf("request body is not JSON: %v", err)
	}
	return decoded
}

func TestClaimRegistrySyncTask(t *testing.T) {
	assertClaimRequest := func(t *testing.T, request *http.Request) {
		if request.URL.Path != "/internal/github-sync/v1/tasks/claim" {
			t.Fatalf("unexpected claim path: %s", request.URL.Path)
		}
		decoded := decodeJSONBody(t, request)
		if decoded["kind"] != "REGISTRY_SYNC" || decoded["protocolMajor"] != float64(1) {
			t.Fatalf("unexpected claim request: %v", decoded)
		}
		capabilities, _ := decoded["capabilities"].([]any)
		if len(capabilities) != 1 || capabilities[0] != RegistrySyncCapability {
			t.Fatalf("claim did not declare the registry capability: %v", decoded)
		}
	}

	t.Run("parses registry block and defaults absent cursor to pageFrom", func(t *testing.T) {
		client := registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
			assertClaimRequest(t, request)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(registryClaimBody))
		})
		task, err := client.ClaimWithCapabilities(context.Background(), "registry-worker",
			"REGISTRY_SYNC", []string{RegistrySyncCapability})
		if err != nil {
			t.Fatal(err)
		}
		if task == nil || task.Registry == nil {
			t.Fatal("claim did not decode the registry block")
		}
		if task.Registry.BaseURL != "https://api.example.com/v1/skills" ||
			task.Registry.PageFrom != 1 || task.Registry.PageTo != 40 || task.Registry.PageSize != 100 {
			t.Fatalf("unexpected registry payload: %+v", task.Registry)
		}
		if task.Registry.CursorPage != 1 {
			t.Fatalf("absent cursorPage was not defaulted to pageFrom: %+v", task.Registry)
		}
	})

	t.Run("keeps a persisted cursor page", func(t *testing.T) {
		client := registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(strings.Replace(registryClaimBody,
				`"pageSize": 100}`, `"pageSize": 100, "cursorPage": 17}`, 1)))
		})
		task, err := client.ClaimWithCapabilities(context.Background(), "registry-worker",
			"REGISTRY_SYNC", []string{RegistrySyncCapability})
		if err != nil {
			t.Fatal(err)
		}
		if task.Registry.CursorPage != 17 {
			t.Fatalf("persisted cursorPage was not kept: %+v", task.Registry)
		}
	})

	t.Run("rejects kinds outside the whitelist", func(t *testing.T) {
		client := registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
			t.Error("claim request escaped the client-side kind whitelist")
		})
		if _, err := client.ClaimWithCapabilities(context.Background(), "worker", "REGISTRY", nil); err == nil {
			t.Fatal("unknown kind was accepted")
		}
	})

	t.Run("rejects a registry task without a registry block", func(t *testing.T) {
		client := registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(strings.Replace(registryClaimBody,
				`,
  "registry": {"baseUrl": "https://api.example.com/v1/skills", "pageFrom": 1, "pageTo": 40, "pageSize": 100}`, "", 1)))
		})
		if _, err := client.ClaimWithCapabilities(context.Background(), "registry-worker",
			"REGISTRY_SYNC", []string{RegistrySyncCapability}); err == nil {
			t.Fatal("registry task without a registry block was accepted")
		}
	})
}

func TestCheckRegistrySkill(t *testing.T) {
	client := registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
		if request.URL.Path != "/internal/github-sync/v1/tasks/task-1/registry-skill-check" {
			t.Fatalf("unexpected path: %s", request.URL.Path)
		}
		decoded := decodeJSONBody(t, request)
		lease, _ := decoded["lease"].(map[string]any)
		if lease == nil || lease["generation"] != float64(2) || lease["token"] != "lease-token" {
			t.Fatalf("lease proof was not mirrored: %v", decoded)
		}
		skill, _ := decoded["registrySkill"].(map[string]any)
		if skill == nil || skill["namespace"] != "anthropic" || skill["slug"] != "code-review" ||
			skill["name"] != "Code Review" || skill["descriptionZh"] != "代码评审" ||
			skill["version"] != "1.2.0" || skill["category"] != "engineering" {
			t.Fatalf("unexpected registry skill payload: %v", skill)
		}
		tags, _ := skill["tags"].([]any)
		if len(tags) != 2 || tags[0] != "go" || tags[1] != "review" {
			t.Fatalf("unexpected tags: %v", skill)
		}
		if skill["raw"] != `{"slug":"code-review","v":3}` {
			t.Fatalf("raw upstream record was not sent verbatim: %v", skill)
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"registrySkip": true, "baselineChanged": false}`))
	})
	skip, err := client.CheckRegistrySkill(context.Background(), "task-1",
		LeaseProof{Generation: 2, Token: "lease-token"}, RegistrySkill{
			Namespace: "anthropic", Slug: "code-review", Name: "Code Review",
			Description: "Reviews code", DescriptionZh: "代码评审", Version: "1.2.0",
			Category: "engineering", Tags: []string{"go", "review"},
			Raw: `{"slug":"code-review","v":3}`,
		})
	if err != nil {
		t.Fatal(err)
	}
	if !skip {
		t.Fatal("registrySkip was not decoded")
	}

	client = registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
		_, _ = w.Write([]byte(`{"registrySkip": false, "baselineChanged": true}`))
	})
	skip, err = client.CheckRegistrySkill(context.Background(), "task-1",
		LeaseProof{Generation: 2, Token: "lease-token"}, RegistrySkill{Namespace: "a", Slug: "b"})
	if err != nil {
		t.Fatal(err)
	}
	if skip {
		t.Fatal("registrySkip=false was not decoded")
	}
}

func TestReportRegistryCursor(t *testing.T) {
	t.Run("sends cursorPage and accepts 204", func(t *testing.T) {
		client := registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
			if request.URL.Path != "/internal/github-sync/v1/tasks/task-1/registry-cursor" {
				t.Fatalf("unexpected path: %s", request.URL.Path)
			}
			decoded := decodeJSONBody(t, request)
			if decoded["cursorPage"] != float64(7) {
				t.Fatalf("unexpected cursor report: %v", decoded)
			}
			lease, _ := decoded["lease"].(map[string]any)
			if lease == nil || lease["token"] != "lease-token" {
				t.Fatalf("lease proof was not mirrored: %v", decoded)
			}
			w.WriteHeader(http.StatusNoContent)
		})
		if err := client.ReportRegistryCursor(context.Background(), "task-1",
			LeaseProof{Generation: 2, Token: "lease-token"}, 7); err != nil {
			t.Fatal(err)
		}
	})
	t.Run("rejects a non-positive page before any request", func(t *testing.T) {
		client := registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
			t.Error("cursor report escaped client-side validation")
		})
		if err := client.ReportRegistryCursor(context.Background(), "task-1",
			LeaseProof{Generation: 2, Token: "lease-token"}, 0); err == nil {
			t.Fatal("non-positive cursor page was accepted")
		}
	})
}

func TestReportPackageRegistrySourceVersion(t *testing.T) {
	report := func(t *testing.T, sourceVersion string) map[string]any {
		var decoded map[string]any
		client := registryTestServer(t, func(w http.ResponseWriter, request *http.Request) {
			if request.URL.Path != "/internal/github-sync/v1/tasks/task-1/packages/report" {
				t.Fatalf("unexpected path: %s", request.URL.Path)
			}
			decoded = decodeJSONBody(t, request)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"ingestionId": "ing-1", "status": "RECEIVED"}`))
		})
		_, err := client.ReportPackage(context.Background(), "task-1",
			LeaseProof{Generation: 2, Token: "lease-token"}, "admission-1", strings.Repeat("a", 40),
			"skills/review", UploadAuthorization{UploadID: "upload-1"}, 128,
			strings.Repeat("d", 64), nil, sourceVersion)
		if err != nil {
			t.Fatal(err)
		}
		return decoded
	}
	if body := report(t, "1.2.3"); body["sourceVersion"] != "1.2.3" {
		t.Fatalf("sourceVersion was not sent: %v", body)
	}
	if _, present := report(t, "")["sourceVersion"]; present {
		t.Fatal("empty sourceVersion was sent on the wire")
	}
}
