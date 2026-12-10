package vip.mate.wiki.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import org.jsoup.Jsoup;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

/** Publication policy for evidence-backed managed image references. */
public final class WikiImageReferences {
    private static final Pattern IMAGE = Pattern.compile("!\\[([^\\]\\r\\n]*)]\\(([^\\s)]+)(?:\\s+\"[^\"]*\")?\\)");
    private static final Pattern MANAGED = Pattern.compile("/api/v1/wiki/knowledge-bases/[1-9][0-9]*/raw/[1-9][0-9]*/images/[a-f0-9]{64}\\.png");
    private static final Pattern HTML_IMAGE = Pattern.compile("<img\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private WikiImageReferences() {}
    private static String visible(String markdown) {
        return markdown.replaceAll("(?s)```.*?```|~~~.*?~~~|`[^`\\n]*`", "");
    }
    private static boolean managed(String url) {
        return url.contains("/api/v1/wiki/knowledge-bases/") && url.contains("/images/");
    }

    public static String preserve(String content, String evidence) {
        Map<String, String> allowed = new LinkedHashMap<>();
        var sources = IMAGE.matcher(visible(evidence == null ? "" : evidence));
        while (sources.find()) {
            if (MANAGED.matcher(sources.group(2)).matches())
                allowed.putIfAbsent(sources.group(2), sources.group());
        }
        var images = IMAGE.matcher(content == null ? "" : content);
        StringBuilder output = new StringBuilder();
        while (images.find()) {
            String url = images.group(2);
            String replacement = managed(url) && !allowed.containsKey(url) ? "" : images.group();
            images.appendReplacement(output, Matcher.quoteReplacement(replacement));
        }
        images.appendTail(output);
        var htmlImages = HTML_IMAGE.matcher(output.toString());
        StringBuilder checked = new StringBuilder();
        while (htmlImages.find()) {
            var image = Jsoup.parseBodyFragment(htmlImages.group()).selectFirst("img");
            String url = image == null ? "" : image.attr("src");
            htmlImages.appendReplacement(checked, Matcher.quoteReplacement(
                    managed(url) && !allowed.containsKey(url) ? "" : htmlImages.group()));
        }
        htmlImages.appendTail(checked);
        output = checked;
        Set<String> displayed = new HashSet<>();
        var rendered = IMAGE.matcher(visible(output.toString()));
        while (rendered.find()) displayed.add(rendered.group(2));
        var renderedHtml = HTML_IMAGE.matcher(visible(output.toString()));
        while (renderedHtml.find()) {
            var image = Jsoup.parseBodyFragment(renderedHtml.group()).selectFirst("img");
            if (image != null) displayed.add(image.attr("src"));
        }
        boolean heading = false;
        for (var entry : allowed.entrySet()) {
            if (displayed.contains(entry.getKey())) continue;
            if (!heading) { output.append("\n\n## 来源图片\n"); heading = true; }
            output.append('\n').append(entry.getValue()).append('\n');
        }
        return output.toString();
    }
}
