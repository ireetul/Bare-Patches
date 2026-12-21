package app.morphe.extension.bare.bookmarks;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@SuppressWarnings("unused")
public final class IncognitoBookmarkHtmlCodec {
    private static final Pattern TAG_PATTERN = Pattern.compile(
            "<(/?)(h3|a|dl)\\b([^>]*)>(?:([^<]*)</(?:h3|a)>)?",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern ATTR_HREF = Pattern.compile(
            "\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ATTR_ADD_DATE = Pattern.compile(
            "\\badd_date\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))",
            Pattern.CASE_INSENSITIVE
    );

    private IncognitoBookmarkHtmlCodec() {
    }

    public static void exportToStream(OutputStream out) throws Exception {
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        writer.write("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n");
        writer.write("<!-- This is an automatically generated file.\n");
        writer.write("     It will be read and overwritten.\n");
        writer.write("     DO NOT EDIT! -->\n");
        writer.write("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n");
        writer.write("<TITLE>Bookmarks</TITLE>\n");
        writer.write("<H1>Bookmarks</H1>\n");
        writer.write("<DL><p>\n");

        writeChildren(writer, IncognitoBookmarkStore.MOBILE_ID, "    ", new HashSet<Long>());

        writer.write("</DL><p>\n");
        writer.flush();
    }

    private static void writeChildren(
            BufferedWriter writer,
            long folderId,
            String indent,
            Set<Long> visited
    ) throws Exception {
        if (!visited.add(folderId)) {
            return;
        }
        long[] childIds = IncognitoBookmarkStore.getChildIds(folderId, 0);
        for (long childId : childIds) {
            IncognitoBookmarkStore.NodeSnapshot item = IncognitoBookmarkStore.getNodeSnapshot(childId, 0);
            if (item == null) {
                continue;
            }
            long addDateSec = item.dateAdded > 0L ? (item.dateAdded / 1000L) : (System.currentTimeMillis() / 1000L);
            if (item.isFolder) {
                writer.write(indent);
                writer.write("<DT><H3 ADD_DATE=\"");
                writer.write(Long.toString(addDateSec));
                writer.write("\">");
                writer.write(escapeHtml(item.title));
                writer.write("</H3>\n");
                writer.write(indent);
                writer.write("<DL><p>\n");
                writeChildren(writer, item.id, indent + "    ", visited);
                writer.write(indent);
                writer.write("</DL><p>\n");
            } else {
                writer.write(indent);
                writer.write("<DT><A HREF=\"");
                writer.write(escapeHtml(item.url));
                writer.write("\" ADD_DATE=\"");
                writer.write(Long.toString(addDateSec));
                writer.write("\">");
                writer.write(escapeHtml(item.title));
                writer.write("</A>\n");
            }
        }
    }

    public static int importFromStream(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = reader.read(buf)) >= 0) {
                sb.append(buf, 0, n);
            }
        }

        int importedCount = 0;
        Deque<Long> folderStack = new ArrayDeque<>();
        folderStack.push(IncognitoBookmarkStore.MOBILE_ID);
        boolean rootDlSeen = false;
        Long pendingFolderId = null;

        IncognitoBookmarkStore.beginBatch();
        try {
            Matcher matcher = TAG_PATTERN.matcher(sb.toString());
            while (matcher.find()) {
                boolean isClosing = "/".equals(matcher.group(1));
                String tag = matcher.group(2).toLowerCase(Locale.ROOT);
                String attrs = matcher.group(3) != null ? matcher.group(3) : "";
                String innerText = matcher.group(4) != null ? matcher.group(4) : "";

                if ("dl".equals(tag)) {
                    if (!isClosing) {
                        if (!rootDlSeen) {
                            rootDlSeen = true;
                        } else if (pendingFolderId != null) {
                            folderStack.push(pendingFolderId);
                            pendingFolderId = null;
                        } else {
                            folderStack.push(folderStack.peek());
                        }
                    } else {
                        pendingFolderId = null;
                        if (folderStack.size() > 1) {
                            folderStack.pop();
                        }
                    }
                } else if (!isClosing && "h3".equals(tag)) {
                    String folderName = unescapeHtml(innerText).trim();
                    long currentParent = folderStack.peek();
                    if (folderStack.size() == 1 && isTopLevelWrapperName(folderName)) {
                        pendingFolderId = IncognitoBookmarkStore.MOBILE_ID;
                    } else {
                        pendingFolderId = IncognitoBookmarkStore.findOrCreateChildFolder(currentParent, folderName);
                    }
                } else if (!isClosing && "a".equals(tag)) {
                    pendingFolderId = null;
                    String href = extractAttr(ATTR_HREF, attrs);
                    if (href == null || href.trim().isEmpty()) {
                        continue;
                    }
                    String cleanUrl = unescapeHtml(href).trim();
                    String title = unescapeHtml(innerText).trim();
                    if (title.isEmpty()) {
                        title = cleanUrl;
                    }
                    long addDateMs = parseAddDateMs(extractAttr(ATTR_ADD_DATE, attrs));
                    long currentParent = folderStack.peek();
                    if (IncognitoBookmarkStore.addBookmarkIfMissing(currentParent, title, cleanUrl, addDateMs)) {
                        importedCount++;
                    }
                }
            }
        } finally {
            IncognitoBookmarkStore.endBatch();
        }
        return importedCount;
    }

    private static boolean isTopLevelWrapperName(String name) {
        if (name == null || name.isEmpty()) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals("incognito bookmarks")
                || lower.equals("mobile bookmarks")
                || lower.equals("bookmarks");
    }

    private static String extractAttr(Pattern pattern, String attrs) {
        Matcher m = pattern.matcher(attrs);
        if (!m.find()) {
            return null;
        }
        if (m.group(1) != null) return m.group(1);
        if (m.group(2) != null) return m.group(2);
        return m.group(3);
    }

    private static long parseAddDateMs(String raw) {
        if (raw == null || raw.isEmpty()) {
            return 0L;
        }
        try {
            long val = Long.parseLong(raw.trim());
            // Netscape Bookmark HTML uses Unix epoch seconds; convert to ms.
            if (val > 0L && val < 100_000_000_000L) {
                return val * 1000L;
            }
            return val;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String escapeHtml(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '&':
                    out.append("&amp;");
                    break;
                case '<':
                    out.append("&lt;");
                    break;
                case '>':
                    out.append("&gt;");
                    break;
                case '"':
                    out.append("&quot;");
                    break;
                case '\'':
                    out.append("&#39;");
                    break;
                default:
                    out.append(c);
                    break;
            }
        }
        return out.toString();
    }

    private static String unescapeHtml(String input) {
        if (input == null || input.isEmpty() || input.indexOf('&') < 0) {
            return input != null ? input : "";
        }
        StringBuilder out = new StringBuilder(input.length());
        int len = input.length();
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '&') {
                int semi = input.indexOf(';', i + 1);
                if (semi > i + 1 && semi - i <= 10) {
                    String entity = input.substring(i + 1, semi);
                    String decoded = decodeEntity(entity);
                    if (decoded != null) {
                        out.append(decoded);
                        i = semi;
                        continue;
                    }
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private static String decodeEntity(String entity) {
        if ("amp".equals(entity)) return "&";
        if ("lt".equals(entity)) return "<";
        if ("gt".equals(entity)) return ">";
        if ("quot".equals(entity)) return "\"";
        if ("apos".equals(entity)) return "'";
        if ("nbsp".equals(entity)) return " ";
        if (entity.startsWith("#")) {
            try {
                int codePoint = (entity.length() > 1 && (entity.charAt(1) == 'x' || entity.charAt(1) == 'X'))
                        ? Integer.parseInt(entity.substring(2), 16)
                        : Integer.parseInt(entity.substring(1), 10);
                if (Character.isValidCodePoint(codePoint)) {
                    return new String(Character.toChars(codePoint));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }
}
