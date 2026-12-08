package registry

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// Record fixtures mirror the measured api.skillhub.cn field shapes
// (2026-12-08); millisecond epochs, nested namespace, string-array tags.
const recordCanonical = `{"namespace":{"canonicalName":"anthropic","publicSlug":"anthropic","handle":"anthropic"},"slug":"code-review","name":"Code Review","description":"Review code changes","description_zh":"代码评审","category":"development","subCategories":["testing"],"tags":["review","quality"],"labels":["dev"],"version":"1.2.0","downloads":1234,"installs":567,"stars":89,"score":4.5,"verified":true,"source":"github","upstream_url":"https://example.com/anthropic/repo","created_at":1733000000000,"updated_at":1733600000000}`

const recordMixedTags = `{"namespace":{"canonicalName":"iflytek","publicSlug":"iflytek","handle":"iflytek"},"slug":"pdf-tools","name":"PDF Tools","description":"Merge PDFs","description_zh":"PDF 工具","category":"office","subCategories":[],"tags":[3,"pdf",true],"labels":[],"version":"0.9.1","downloads":9,"installs":4,"stars":2,"score":4.1,"verified":false,"source":"github","upstream_url":"https://example.com/iflytek/pdf","created_at":1732000000000,"updated_at":1732500000000}`

func pageJSON(records string, total int) string {
	return fmt.Sprintf(`{"code":0,"data":{"skills":[%s],"total":%d},"message":"success"}`, records, total)
}

func TestFetchPageParsesSkills(t *testing.T) {
	var gotPage, gotPageSize string
	stub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/skills" {
			http.NotFound(w, r)
			return
		}
		query := r.URL.Query()
		gotPage, gotPageSize = query.Get("page"), query.Get("pageSize")
		_, _ = w.Write([]byte(pageJSON(recordCanonical+","+recordMixedTags, 257566)))
	}))
	defer stub.Close()

	skills, total, err := FetchPage(context.Background(), stub.Client(), stub.URL, 3, 100,
		[]string{strings.TrimPrefix(stub.URL, "http://")})
	if err != nil {
		t.Fatalf("FetchPage: %v", err)
	}
	if gotPage != "3" || gotPageSize != "100" {
		t.Fatalf("list query carried page=%q pageSize=%q", gotPage, gotPageSize)
	}
	if total != 257566 {
		t.Fatalf("total = %d, want 257566", total)
	}
	if len(skills) != 2 {
		t.Fatalf("parsed %d skills, want 2", len(skills))
	}
	first := skills[0]
	if first.Namespace != "anthropic" || first.Slug != "code-review" || first.Name != "Code Review" ||
		first.Description != "Review code changes" || first.DescriptionZh != "代码评审" ||
		first.Version != "1.2.0" || first.Category != "development" {
		t.Fatalf("mapping incomplete: %+v", first)
	}
	if len(first.Tags) != 2 || first.Tags[0] != "review" || first.Tags[1] != "quality" {
		t.Fatalf("tags = %v", first.Tags)
	}
	if first.Raw != recordCanonical {
		t.Fatalf("raw record not verbatim:\n got: %s\nwant: %s", first.Raw, recordCanonical)
	}
	second := skills[1]
	// Non-string tag entries are stringified rather than failing the page.
	if len(second.Tags) != 3 || second.Tags[0] != "3" || second.Tags[1] != "pdf" || second.Tags[2] != "true" {
		t.Fatalf("mixed tags = %v", second.Tags)
	}
	if second.Raw != recordMixedTags {
		t.Fatalf("second raw record not verbatim:\n got: %s\nwant: %s", second.Raw, recordMixedTags)
	}
}

func TestFetchPageRejectsForeignHost(t *testing.T) {
	stub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(pageJSON(recordCanonical, 1)))
	}))
	defer stub.Close()

	for name, allowedHosts := range map[string][]string{
		"explicit list":    {"api.skillhub.cn"},
		"default list":     nil,
		"suffix mismatch":  {"skillhub.cn"},
		"subdomain trick":  {"api.skillhub.cn.evil.example"},
		"userinfo in list": {"api.skillhub.cn:443"},
	} {
		if _, _, err := FetchPage(context.Background(), stub.Client(), stub.URL, 1, 100, allowedHosts); err == nil {
			t.Fatalf("%s: foreign host accepted", name)
		}
	}

	redirectStub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, stub.URL+"/api/skills", http.StatusFound)
	}))
	defer redirectStub.Close()
	host := strings.TrimPrefix(redirectStub.URL, "http://")
	if _, _, err := FetchPage(context.Background(), redirectStub.Client(), redirectStub.URL, 1, 100,
		[]string{host}); err == nil {
		t.Fatal("redirect to a foreign host accepted")
	}
}

func TestFetchPageToleratesReordering(t *testing.T) {
	// Upstream updated_at values repeat within and across pages and carry no
	// stable order; parsing must keep every record and never dedup on them.
	// recordCanonical already carries the shared timestamp 1733600000000.
	recordA := recordCanonical
	recordB := strings.Replace(recordMixedTags, `"updated_at":1732500000000`, `"updated_at":1733600000000`, 1)
	recordC := strings.Replace(recordCanonical, `"slug":"code-review"`, `"slug":"doc-writer"`, 1)
	recordD := strings.Replace(recordC, `"slug":"doc-writer"`, `"slug":"sql-helper"`, 1)
	pages := map[string]string{
		"1": pageJSON(recordA+","+recordB, 4),
		"2": pageJSON(recordC+","+recordD, 4),
	}
	stub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, ok := pages[r.URL.Query().Get("page")]
		if !ok {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(body))
	}))
	defer stub.Close()
	host := strings.TrimPrefix(stub.URL, "http://")

	seen := make(map[string]int)
	for page := 1; page <= 2; page++ {
		skills, total, err := FetchPage(context.Background(), stub.Client(), stub.URL, page, 2, []string{host})
		if err != nil {
			t.Fatalf("page %d: %v", page, err)
		}
		if total != 4 {
			t.Fatalf("page %d total = %d, want 4", page, total)
		}
		if len(skills) != 2 {
			t.Fatalf("page %d parsed %d skills, want 2 (dedup on updated_at?)", page, len(skills))
		}
		for _, skill := range skills {
			seen[skill.Slug]++
		}
	}
	for _, slug := range []string{"code-review", "pdf-tools", "doc-writer", "sql-helper"} {
		if seen[slug] != 1 {
			t.Fatalf("slug %q seen %d times, want 1", slug, seen[slug])
		}
	}
}

func TestFetchPageRejectsUpstreamEnvelopeErrors(t *testing.T) {
	stub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"code":1001,"data":{},"message":"rate limited"}`))
	}))
	defer stub.Close()
	host := strings.TrimPrefix(stub.URL, "http://")
	if _, _, err := FetchPage(context.Background(), stub.Client(), stub.URL, 1, 100, []string{host}); err == nil {
		t.Fatal("non-zero envelope code accepted")
	}
}
