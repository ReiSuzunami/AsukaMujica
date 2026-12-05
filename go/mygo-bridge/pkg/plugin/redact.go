package plugin

import (
	"regexp"
	"strings"
)

const maxLogChars = 500

var (
	logHeaderLineRe = regexp.MustCompile(`(?i)\b(set-cookie|cookie|proxy-authorization|authorization|(?:[a-z0-9]+-)+[a-z0-9-]*(?:auth|token|key|secret|session)[a-z0-9-]*|[a-z0-9-]*(?:auth|token|key|secret|session)(?:-[a-z0-9]+)+)\s*:\s*[^\r\n]*`)
	logBearerRe     = regexp.MustCompile(`(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{4,}`)
	logURIRe        = regexp.MustCompile(`(?i)\b([a-z][a-z0-9+.-]*)://[^\s"'<>]+`)
	logSecretPairRe = regexp.MustCompile(`(?i)\b(MUSIC_U|MUSIC_A|MUSIC_R_T|MUSIC_A_T|__csrf|csrf_token|csrf|access_token|refresh_token|auth_token|id_token|token|codekey|unikey|sessionid|session|sid|password|passwd|secret|client_secret|api_key|apikey|ticket|cookie|authorization)(['"]?\s*[=:]\s*)("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|[^\s;&,"'}\]]+)`)
	logTextBlobRe   = regexp.MustCompile(`[A-Za-z0-9+/_-]{40,}={0,2}`)
	logPathBlobRe   = regexp.MustCompile(`[A-Za-z0-9+_-]{40,}={0,2}`)
	logControlRe    = regexp.MustCompile(`[\x00-\x1f\x7f]+`)
)

// RedactLog masks credential headers, Bearer/Basic tokens, exact credential
// key-value pairs with values >= 16 chars (including URL values), URI userinfo,
// query values, fragments, opaque path segments >= 40 chars, and opaque text
// blobs >= 40 chars, while preserving readable URL paths and benign JSON.
func RedactLog(raw string) string {
	if raw == "" {
		return ""
	}
	s := logHeaderLineRe.ReplaceAllString(raw, "$1: [redacted]")
	s = logBearerRe.ReplaceAllString(s, "$1 [redacted]")
	s = redactSecretPairs(s)
	s = redactURIsAndBlobs(s)
	s = strings.TrimSpace(logControlRe.ReplaceAllString(s, " "))
	runes := []rune(s)
	if len(runes) > maxLogChars {
		s = strings.TrimSpace(string(runes[:maxLogChars-1])) + "…"
	}
	return s
}

func redactURIsAndBlobs(s string) string {
	matches := logURIRe.FindAllStringIndex(s, -1)
	if len(matches) == 0 {
		return logTextBlobRe.ReplaceAllString(s, "[redacted]")
	}
	var out strings.Builder
	out.Grow(len(s))
	last := 0
	for _, m := range matches {
		out.WriteString(logTextBlobRe.ReplaceAllString(s[last:m[0]], "[redacted]"))
		out.WriteString(redactLogURI(s[m[0]:m[1]]))
		last = m[1]
	}
	out.WriteString(logTextBlobRe.ReplaceAllString(s[last:], "[redacted]"))
	return out.String()
}

func redactSecretPairs(s string) string {
	idxs := logSecretPairRe.FindAllStringSubmatchIndex(s, -1)
	if len(idxs) == 0 {
		return s
	}
	var out strings.Builder
	out.Grow(len(s))
	last := 0
	for _, m := range idxs {
		out.WriteString(s[last:m[0]])
		val := s[m[6]:m[7]]
		quote, unquoted := "", val
		if len(val) >= 2 && ((val[0] == '"' && val[len(val)-1] == '"') || (val[0] == '\'' && val[len(val)-1] == '\'')) {
			quote, unquoted = val[:1], val[1:len(val)-1]
		}
		if unquoted == "[redacted]" || len(unquoted) < 16 {
			out.WriteString(s[m[0]:m[1]])
		} else {
			out.WriteString(s[m[0]:m[6]])
			out.WriteString(quote + "[redacted]" + quote)
		}
		last = m[1]
	}
	out.WriteString(s[last:])
	return out.String()
}

func redactLogURI(raw string) string {
	idx := strings.Index(raw, "://")
	if idx < 0 {
		return "[url]"
	}
	scheme, rest := raw[:idx], raw[idx+3:]
	if hash := strings.IndexByte(rest, '#'); hash >= 0 {
		rest = rest[:hash]
	}
	query := ""
	if q := strings.IndexByte(rest, '?'); q >= 0 {
		query, rest = rest[q+1:], rest[:q]
	}
	authority, path := rest, ""
	if slash := strings.IndexByte(rest, '/'); slash >= 0 {
		authority, path = rest[:slash], rest[slash:]
	}
	if at := strings.LastIndexByte(authority, '@'); at >= 0 {
		authority = authority[at+1:]
	}
	path = logPathBlobRe.ReplaceAllString(path, "[redacted]")
	out := scheme + "://" + authority + path
	if query != "" {
		var masked []string
		for _, p := range strings.Split(query, "&") {
			if p == "" {
				continue
			}
			if eq := strings.IndexByte(p, '='); eq >= 0 {
				masked = append(masked, p[:eq]+"=[redacted]")
			} else {
				masked = append(masked, "[redacted]")
			}
		}
		if len(masked) > 0 {
			out += "?" + strings.Join(masked, "&")
		}
	}
	return out
}
