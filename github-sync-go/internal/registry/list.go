// Package registry reads the public api.skillhub.cn catalog and installation
// packages for REGISTRY_SYNC workers. Task payloads are never trusted: request
// hosts must pass the API allowlist and download redirects must pass the
// download allowlist, both exact host[:port] matches.
package registry

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/iflytek/skillhub/github-sync-go/internal/controlplane"
)

// defaultAllowedHosts mirrors SKILLHUB_GITHUB_SYNC_REGISTRY_ALLOWED_HOSTS.
var defaultAllowedHosts = []string{"api.skillhub.cn"}

// maxPageBytes bounds one untrusted catalog page (~100 records plus slack).
const maxPageBytes = 64 << 20

// FetchPage reads one catalog page from {baseURL}/api/skills and returns the
// mapped skills plus the upstream total. Upstream ordering and updated_at
// values are known to be unstable; records are returned as received, and
// incremental decisions belong to the Java-side baseline diff, not here.
func FetchPage(ctx context.Context, client *http.Client, baseURL string, page, pageSize int,
	allowedHosts []string) ([]controlplane.RegistrySkill, int, error) {
	parsed, err := url.Parse(baseURL)
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" ||
		parsed.User != nil || parsed.RawQuery != "" || parsed.Fragment != "" || client == nil {
		return nil, 0, errors.New("invalid registry list request")
	}
	if page < 1 || pageSize < 1 {
		return nil, 0, errors.New("invalid registry list request")
	}
	if len(allowedHosts) == 0 {
		allowedHosts = defaultAllowedHosts
	}
	if !hostAllowed(parsed.Host, allowedHosts) {
		return nil, 0, fmt.Errorf("registry host %q is outside the allowlist", parsed.Host)
	}
	query := url.Values{}
	query.Set("page", strconv.Itoa(page))
	query.Set("pageSize", strconv.Itoa(pageSize))
	request, err := http.NewRequestWithContext(ctx, http.MethodGet,
		strings.TrimRight(baseURL, "/")+"/api/skills?"+query.Encode(), nil)
	if err != nil {
		return nil, 0, err
	}
	// A shallow copy keeps the caller's transport and timeout while fencing redirects.
	fenced := *client
	fenced.CheckRedirect = func(request *http.Request, _ []*http.Request) error {
		if !hostAllowed(request.URL.Host, allowedHosts) {
			return fmt.Errorf("%w: %q", ErrForeignRedirect, request.URL.Host)
		}
		return nil
	}
	response, err := fenced.Do(request)
	if err != nil {
		return nil, 0, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return nil, 0, fmt.Errorf("registry list returned HTTP %d", response.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, maxPageBytes+1))
	if err != nil {
		return nil, 0, err
	}
	if len(body) > maxPageBytes {
		return nil, 0, errors.New("registry list page exceeds size limit")
	}
	var envelope struct {
		Code int `json:"code"`
		Data struct {
			Skills []json.RawMessage `json:"skills"`
			Total  int               `json:"total"`
		} `json:"data"`
	}
	if err := json.Unmarshal(body, &envelope); err != nil {
		return nil, 0, fmt.Errorf("decode registry list page: %w", err)
	}
	if envelope.Code != 0 {
		return nil, 0, fmt.Errorf("registry list returned code %d", envelope.Code)
	}
	skills := make([]controlplane.RegistrySkill, 0, len(envelope.Data.Skills))
	for _, raw := range envelope.Data.Skills {
		var record upstreamSkill
		if err := json.Unmarshal(raw, &record); err != nil {
			return nil, 0, fmt.Errorf("decode registry skill record: %w", err)
		}
		skills = append(skills, controlplane.RegistrySkill{
			Namespace:     record.Namespace.CanonicalName,
			Handle:        record.Namespace.Handle,
			Slug:          record.Slug,
			Name:          record.Name,
			Description:   record.Description,
			DescriptionZh: record.DescriptionZh,
			Version:       record.Version,
			Category:      record.Category,
			Tags:          record.Tags,
			Raw:           string(raw),
		})
	}
	return skills, envelope.Data.Total, nil
}

// hostAllowed compares the full host[:port]; like ALLOWED_S3_HOSTS the
// allowlist is exact-match, so lookalike suffixes and subdomains fail.
func hostAllowed(host string, allowedHosts []string) bool {
	for _, allowed := range allowedHosts {
		if host == allowed {
			return true
		}
	}
	return false
}

type upstreamSkill struct {
	Namespace     upstreamNamespace `json:"namespace"`
	Slug          string            `json:"slug"`
	Name          string            `json:"name"`
	Description   string            `json:"description"`
	DescriptionZh string            `json:"description_zh"`
	Category      string            `json:"category"`
	Version       string            `json:"version"`
	Tags          upstreamTags      `json:"tags"`
}

type upstreamNamespace struct {
	CanonicalName string `json:"canonicalName"`
	Handle        string `json:"handle"`
}

// upstreamTags keeps the upstream schema non-contractual: entries beyond
// plain strings are stringified instead of failing the whole catalog page.
type upstreamTags []string

func (tags *upstreamTags) UnmarshalJSON(data []byte) error {
	var entries []json.RawMessage
	if err := json.Unmarshal(data, &entries); err != nil {
		return fmt.Errorf("registry tags must be an array: %w", err)
	}
	values := make(upstreamTags, 0, len(entries))
	for _, entry := range entries {
		var text string
		if err := json.Unmarshal(entry, &text); err != nil {
			text = string(entry)
		}
		values = append(values, text)
	}
	*tags = values
	return nil
}
