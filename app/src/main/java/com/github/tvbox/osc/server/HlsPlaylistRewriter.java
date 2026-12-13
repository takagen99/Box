package com.github.tvbox.osc.server;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure HLS playlist rewriter for local concurrent segment prefetching.
 */
public class HlsPlaylistRewriter {
    private static final Pattern URI_ATTR_PATTERN = Pattern.compile("URI=\"([^\"]+)\"");

    public static class RewriteResult {
        public final String content;
        public final boolean isMaster;
        public final boolean isLive;
        public final List<String> segmentUrls;
        public final List<String> variantUrls;

        public RewriteResult(String content, boolean isMaster, boolean isLive,
                             List<String> segmentUrls, List<String> variantUrls) {
            this.content = content;
            this.isMaster = isMaster;
            this.isLive = isLive;
            this.segmentUrls = segmentUrls;
            this.variantUrls = variantUrls;
        }
    }

    public static boolean isMasterPlaylist(String m3u8) {
        return m3u8 != null && m3u8.contains("#EXT-X-STREAM-INF");
    }

    public static boolean isLivePlaylist(String m3u8) {
        if (m3u8 == null) return false;
        return !isMasterPlaylist(m3u8) && !m3u8.contains("#EXT-X-ENDLIST");
    }

    public static String resolveUrl(String baseUrl, String ref) {
        if (ref == null) return "";
        String trimmed = ref.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        if (baseUrl == null || baseUrl.isEmpty()) {
            return trimmed;
        }
        try {
            URI base = URI.create(baseUrl);
            if (trimmed.startsWith("//")) {
                return base.getScheme() + ":" + trimmed;
            }
            return base.resolve(trimmed).toString();
        } catch (Throwable ignored) {
            if (trimmed.startsWith("/")) {
                int schemeEnd = baseUrl.indexOf("://");
                if (schemeEnd > 0) {
                    int hostEnd = baseUrl.indexOf('/', schemeEnd + 3);
                    String origin = hostEnd > 0 ? baseUrl.substring(0, hostEnd) : baseUrl;
                    return origin + trimmed;
                }
            }
            int lastSlash = baseUrl.lastIndexOf('/');
            return (lastSlash >= 0 ? baseUrl.substring(0, lastSlash + 1) : baseUrl) + trimmed;
        }
    }

    private static String rewriteTagUri(String line, String baseUrl) {
        Matcher matcher = URI_ATTR_PATTERN.matcher(line);
        if (!matcher.find()) {
            return line;
        }
        String rawUri = matcher.group(1);
        String resolved = resolveUrl(baseUrl, rawUri);
        StringBuffer sb = new StringBuffer();
        matcher.appendReplacement(sb, Matcher.quoteReplacement("URI=\"" + resolved + "\""));
        matcher.appendTail(sb);
        return sb.toString();
    }

    /**
     * Rewrites VOD HLS playlists so segment URLs point to localProxyPrefix + "seg/<i>.ts"
     * and master variants point to localProxyPrefix + "v/<n>/index.m3u8".
     * Live playlists (no #EXT-X-ENDLIST) are returned unchanged.
     */
    public static RewriteResult rewrite(String m3u8, String baseUrl, String localProxyPrefix) {
        List<String> segments = new ArrayList<>();
        List<String> variants = new ArrayList<>();
        if (m3u8 == null || m3u8.isEmpty()) {
            return new RewriteResult("", false, false, segments, variants);
        }

        boolean master = isMasterPlaylist(m3u8);
        boolean live = isLivePlaylist(m3u8);
        if (live) {
            return new RewriteResult(m3u8, false, true, segments, variants);
        }

        String normalized = m3u8.replace("\r\n", "\n");
        String[] lines = normalized.split("\n", -1);
        StringBuilder out = new StringBuilder(normalized.length() + 512);
        boolean nextIsVariant = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                if (i < lines.length - 1) out.append('\n');
                continue;
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-KEY") || trimmed.startsWith("#EXT-X-MAP")) {
                    out.append(rewriteTagUri(trimmed, baseUrl));
                } else {
                    out.append(trimmed);
                }
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    nextIsVariant = true;
                }
            } else {
                String absoluteUrl = resolveUrl(baseUrl, trimmed);
                if (master && nextIsVariant) {
                    int variantIdx = variants.size();
                    variants.add(absoluteUrl);
                    out.append(localProxyPrefix).append("v/").append(variantIdx).append("/index.m3u8");
                    nextIsVariant = false;
                } else if (!master) {
                    int segIdx = segments.size();
                    segments.add(absoluteUrl);
                    out.append(localProxyPrefix).append("seg/").append(segIdx).append(".ts");
                } else {
                    out.append(absoluteUrl);
                }
            }
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return new RewriteResult(out.toString(), master, false, segments, variants);
    }
}
