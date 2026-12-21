package app.morphe.extension.bare.bookmarks;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@SuppressWarnings("unused")
public final class IncognitoBookmarkStore {
    private static final String TAG = "IncognitoBookmarks";
    private static final String STORE_FILENAME = "incognito_bookmarks.json";
    private static final String TMP_FILENAME = "incognito_bookmarks.json.tmp";

    public static final long ROOT_ID = 1L;
    public static final long MOBILE_ID = 2L;
    public static final String BASE_FOLDER_TITLE = "Incognito Bookmarks";

    private static final Object LOCK = new Object();
    private static volatile boolean sInitialized;
    private static File sStoreFile;
    private static File sTmpFile;
    private static long sNextId = 3L;
    private static int sBatchDepth;
    private static boolean sDirtyInBatch;

    private static final Map<Long, Node> sNodes = new HashMap<>();
    private static final Map<String, List<Long>> sUrlIndex = new HashMap<>();

    private IncognitoBookmarkStore() {
    }

    private static final class Node {
        final long id;
        long parentId;
        String title;
        String url;
        final boolean isFolder;
        final boolean isEditable;
        final long dateAdded;
        long dateLastOpened;
        final List<Long> children;

        Node(
                long id,
                long parentId,
                String title,
                String url,
                boolean isFolder,
                boolean isEditable,
                long dateAdded,
                long dateLastOpened
        ) {
            this.id = id;
            this.parentId = parentId;
            this.title = title != null ? title : "";
            this.url = url != null ? url : "";
            this.isFolder = isFolder;
            this.isEditable = isEditable;
            this.dateAdded = dateAdded;
            this.dateLastOpened = dateLastOpened;
            this.children = isFolder ? new ArrayList<>() : null;
        }

        NodeSnapshot toSnapshot() {
            return new NodeSnapshot(
                    id,
                    parentId,
                    title,
                    url,
                    isFolder,
                    isEditable,
                    dateAdded,
                    dateLastOpened
            );
        }
    }

    public static final class NodeSnapshot {
        public final long id;
        public final long parentId;
        public final String title;
        public final String url;
        public final boolean isFolder;
        public final boolean isEditable;
        public final long dateAdded;
        public final long dateLastOpened;

        NodeSnapshot(
                long id,
                long parentId,
                String title,
                String url,
                boolean isFolder,
                boolean isEditable,
                long dateAdded,
                long dateLastOpened
        ) {
            this.id = id;
            this.parentId = parentId;
            this.title = title;
            this.url = url;
            this.isFolder = isFolder;
            this.isEditable = isEditable;
            this.dateAdded = dateAdded;
            this.dateLastOpened = dateLastOpened;
        }
    }

    public static final class AddResult {
        public final long newId;
        public final long parentId;
        public final int index;
        public final NodeSnapshot parentSnapshot;

        AddResult(long newId, long parentId, int index, NodeSnapshot parentSnapshot) {
            this.newId = newId;
            this.parentId = parentId;
            this.index = index;
            this.parentSnapshot = parentSnapshot;
        }
    }

    public static final class DeleteResult {
        public final int oldIndex;
        public final NodeSnapshot parentSnapshot;
        public final NodeSnapshot removedSnapshot;

        DeleteResult(int oldIndex, NodeSnapshot parentSnapshot, NodeSnapshot removedSnapshot) {
            this.oldIndex = oldIndex;
            this.parentSnapshot = parentSnapshot;
            this.removedSnapshot = removedSnapshot;
        }
    }

    public static final class MoveResult {
        public final int oldIndex;
        public final int newIndex;
        public final NodeSnapshot oldParentSnapshot;
        public final NodeSnapshot newParentSnapshot;

        MoveResult(
                int oldIndex,
                int newIndex,
                NodeSnapshot oldParentSnapshot,
                NodeSnapshot newParentSnapshot
        ) {
            this.oldIndex = oldIndex;
            this.newIndex = newIndex;
            this.oldParentSnapshot = oldParentSnapshot;
            this.newParentSnapshot = newParentSnapshot;
        }
    }

    public static void ensureInitialized(Context context) {
        if (sInitialized && sStoreFile != null) {
            return;
        }
        synchronized (LOCK) {
            if (sInitialized && sStoreFile != null) {
                return;
            }
            if (context != null && sStoreFile == null) {
                Context appCtx = context.getApplicationContext();
                if (appCtx == null) {
                    appCtx = context;
                }
                File dir = appCtx.getNoBackupFilesDir();
                if (dir == null) {
                    dir = appCtx.getFilesDir();
                }
                if (dir != null) {
                    if (!dir.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        dir.mkdirs();
                    }
                    sStoreFile = new File(dir, STORE_FILENAME);
                    sTmpFile = new File(dir, TMP_FILENAME);
                }
            }
            if (sStoreFile != null) {
                if (!loadFromDiskLocked()) {
                    ensureTreePresentLocked();
                }
                sInitialized = true;
            } else {
                ensureTreePresentLocked();
            }
        }
    }

    public static void beginBatch() {
        synchronized (LOCK) {
            sBatchDepth++;
        }
    }

    public static void endBatch() {
        synchronized (LOCK) {
            if (sBatchDepth > 0) {
                sBatchDepth--;
            }
            if (sBatchDepth == 0 && sDirtyInBatch) {
                sDirtyInBatch = false;
                saveToDiskLocked();
            }
        }
    }

    public static boolean exists(long id, int type) {
        if (type != 0) {
            return false;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            return sNodes.containsKey(id);
        }
    }

    public static NodeSnapshot getNodeSnapshot(long id, int type) {
        if (type != 0) {
            return null;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node node = sNodes.get(id);
            return node != null ? node.toSnapshot() : null;
        }
    }

    public static int getChildCount(long folderId, int type) {
        if (type != 0) {
            return 0;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node folder = sNodes.get(folderId);
            if (folder == null || !folder.isFolder) {
                return 0;
            }
            return folder.children.size();
        }
    }

    public static long[] getChildIds(long folderId, int type) {
        if (type != 0) {
            return new long[0];
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node folder = sNodes.get(folderId);
            if (folder == null || !folder.isFolder) {
                return new long[0];
            }
            return toLongArray(folder.children);
        }
    }

    public static long[] getTopLevelFolderIds() {
        synchronized (LOCK) {
            ensureTreePresentLocked();
            return new long[]{MOBILE_ID};
        }
    }

    public static AddResult addBookmark(long parentId, int index, String title, String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node parent = resolveWritableParentLocked(parentId);
            long newId = sNextId++;
            long now = System.currentTimeMillis();
            String safeTitle = (title == null || title.isEmpty()) ? url : title;
            Node node = new Node(newId, parent.id, safeTitle, url, false, true, now, 0L);

            int insertIndex = clampIndex(index, parent.children.size());
            sNodes.put(newId, node);
            parent.children.add(insertIndex, newId);
            indexUrlLocked(url, newId);
            persistLocked();
            return new AddResult(newId, parent.id, insertIndex, parent.toSnapshot());
        }
    }

    public static AddResult addFolder(long parentId, int index, String title) {
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node parent = resolveWritableParentLocked(parentId);
            long newId = sNextId++;
            long now = System.currentTimeMillis();
            String safeTitle = (title == null || title.trim().isEmpty()) ? "New folder" : title.trim();
            Node node = new Node(newId, parent.id, safeTitle, "", true, true, now, 0L);

            int insertIndex = clampIndex(index, parent.children.size());
            sNodes.put(newId, node);
            parent.children.add(insertIndex, newId);
            persistLocked();
            return new AddResult(newId, parent.id, insertIndex, parent.toSnapshot());
        }
    }

    public static long findOrCreateChildFolder(long parentId, String title) {
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node parent = resolveWritableParentLocked(parentId);
            String cleanTitle = (title == null || title.trim().isEmpty()) ? "Imported" : title.trim();
            for (Long childId : parent.children) {
                Node child = sNodes.get(childId);
                if (child != null && child.isFolder && child.title.equals(cleanTitle)) {
                    return child.id;
                }
            }
            AddResult created = addFolder(parent.id, parent.children.size(), cleanTitle);
            return created != null ? created.newId : parent.id;
        }
    }

    public static boolean hasUrlInFolder(long folderId, String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node folder = sNodes.get(folderId);
            if (folder == null || !folder.isFolder) {
                return false;
            }
            for (Long childId : folder.children) {
                Node child = sNodes.get(childId);
                if (child != null && !child.isFolder && url.equals(child.url)) {
                    return true;
                }
            }
            return false;
        }
    }

    public static boolean addBookmarkIfMissing(long parentId, String title, String url) {
        return addBookmarkIfMissing(parentId, title, url, 0L);
    }

    public static boolean addBookmarkIfMissing(long parentId, String title, String url, long dateAddedMs) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node parent = resolveWritableParentLocked(parentId);
            if (hasUrlInFolder(parent.id, url)) {
                return false;
            }
            long newId = sNextId++;
            long timestamp = dateAddedMs > 0L ? dateAddedMs : System.currentTimeMillis();
            String safeTitle = (title == null || title.isEmpty()) ? url : title;
            Node node = new Node(newId, parent.id, safeTitle, url, false, true, timestamp, 0L);
            sNodes.put(newId, node);
            parent.children.add(newId);
            indexUrlLocked(url, newId);
            persistLocked();
            return true;
        }
    }

    public static DeleteResult deleteBookmark(long id, int type) {
        if (type != 0 || id == ROOT_ID || id == MOBILE_ID) {
            return null;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node target = sNodes.get(id);
            if (target == null || !target.isEditable) {
                return null;
            }
            Node parent = sNodes.get(target.parentId);
            int oldIndex = -1;
            if (parent != null && parent.isFolder) {
                oldIndex = parent.children.indexOf(id);
                if (oldIndex >= 0) {
                    parent.children.remove(oldIndex);
                }
            }
            NodeSnapshot removedSnapshot = target.toSnapshot();
            removeSubtreeLocked(target, new HashSet<Long>());
            persistLocked();
            return new DeleteResult(
                    Math.max(oldIndex, 0),
                    parent != null ? parent.toSnapshot() : null,
                    removedSnapshot
            );
        }
    }

    public static NodeSnapshot setTitle(long id, int type, String newTitle) {
        if (type != 0 || id == ROOT_ID || id == MOBILE_ID) {
            return null;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node node = sNodes.get(id);
            if (node == null || !node.isEditable) {
                return null;
            }
            node.title = newTitle != null ? newTitle : "";
            persistLocked();
            return node.toSnapshot();
        }
    }

    public static NodeSnapshot setUrl(long id, int type, String newUrl) {
        if (type != 0 || id == ROOT_ID || id == MOBILE_ID || newUrl == null || newUrl.isEmpty()) {
            return null;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node node = sNodes.get(id);
            if (node == null || node.isFolder || !node.isEditable) {
                return null;
            }
            if (!newUrl.equals(node.url)) {
                unindexUrlLocked(node.url, node.id);
                node.url = newUrl;
                indexUrlLocked(newUrl, node.id);
                persistLocked();
            }
            return node.toSnapshot();
        }
    }

    public static MoveResult moveBookmark(long id, long newParentId, int requestedIndex) {
        if (id == ROOT_ID || id == MOBILE_ID) {
            return null;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node node = sNodes.get(id);
            if (node == null || !node.isEditable) {
                return null;
            }
            Node newParent = resolveWritableParentLocked(newParentId);
            if (node.isFolder && isSelfOrDescendantLocked(node.id, newParent.id)) {
                return null;
            }
            Node oldParent = sNodes.get(node.parentId);
            int oldIndex = 0;
            if (oldParent != null && oldParent.isFolder) {
                int idx = oldParent.children.indexOf(id);
                if (idx >= 0) {
                    oldIndex = idx;
                    oldParent.children.remove(idx);
                }
            }
            int targetIndex = requestedIndex;
            if (oldParent != null && oldParent.id == newParent.id && oldIndex < targetIndex) {
                targetIndex--;
            }
            targetIndex = clampIndex(targetIndex, newParent.children.size());
            node.parentId = newParent.id;
            newParent.children.add(targetIndex, id);
            persistLocked();
            return new MoveResult(
                    oldIndex,
                    targetIndex,
                    oldParent != null ? oldParent.toSnapshot() : null,
                    newParent.toSnapshot()
            );
        }
    }

    public static NodeSnapshot reorderChildren(long folderId, long[] orderedChildIds) {
        if (orderedChildIds == null) {
            return null;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node folder = sNodes.get(folderId);
            if (folder == null || !folder.isFolder) {
                return null;
            }
            Set<Long> existing = new HashSet<>(folder.children);
            List<Long> reordered = new ArrayList<>(folder.children.size());
            Set<Long> seen = new HashSet<>();
            for (long childId : orderedChildIds) {
                if (existing.contains(childId) && seen.add(childId)) {
                    reordered.add(childId);
                }
            }
            for (Long remaining : folder.children) {
                if (seen.add(remaining)) {
                    reordered.add(remaining);
                }
            }
            folder.children.clear();
            folder.children.addAll(reordered);
            persistLocked();
            return folder.toSnapshot();
        }
    }

    public static long findBookmarkByUrl(String url) {
        if (url == null || url.isEmpty()) {
            return -1L;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            List<Long> matches = sUrlIndex.get(url);
            if (matches == null || matches.isEmpty()) {
                return -1L;
            }
            long bestId = -1L;
            long bestDate = Long.MIN_VALUE;
            for (Long id : matches) {
                Node node = sNodes.get(id);
                if (node == null || node.isFolder) {
                    continue;
                }
                if (node.dateAdded > bestDate || (node.dateAdded == bestDate && node.id > bestId)) {
                    bestDate = node.dateAdded;
                    bestId = node.id;
                }
            }
            return bestId;
        }
    }

    public static long[] search(String query, int maxResults) {
        if (maxResults <= 0) {
            return new long[0];
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            String trimmed = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
            String[] terms = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");

            List<Node> matches = new ArrayList<>();
            for (Node node : sNodes.values()) {
                if (node.id == ROOT_ID || node.id == MOBILE_ID) {
                    continue;
                }
                if (terms.length == 0 || matchesAllTerms(node, terms)) {
                    matches.add(node);
                }
            }
            Collections.sort(matches, new Comparator<Node>() {
                @Override
                public int compare(Node a, Node b) {
                    int cmp = Long.compare(b.dateAdded, a.dateAdded);
                    return cmp != 0 ? cmp : Long.compare(b.id, a.id);
                }
            });
            int count = Math.min(matches.size(), maxResults);
            long[] ids = new long[count];
            for (int i = 0; i < count; i++) {
                ids[i] = matches.get(i).id;
            }
            return ids;
        }
    }

    public static int getTotalBookmarkCount(long folderId, int type) {
        if (type != 0) {
            return 0;
        }
        synchronized (LOCK) {
            ensureTreePresentLocked();
            Node folder = sNodes.get(folderId);
            if (folder == null || !folder.isFolder) {
                return 0;
            }
            return countNonFolderDescendantsLocked(folder, new HashSet<Long>());
        }
    }

    public static int importFromHtml(InputStream in) throws Exception {
        return IncognitoBookmarkHtmlCodec.importFromStream(in);
    }

    public static void exportToHtml(OutputStream out) throws Exception {
        IncognitoBookmarkHtmlCodec.exportToStream(out);
    }

    private static boolean matchesAllTerms(Node node, String[] terms) {
        String lowerTitle = node.title.toLowerCase(Locale.ROOT);
        String lowerUrl = node.url.toLowerCase(Locale.ROOT);
        for (String term : terms) {
            if (!lowerTitle.contains(term) && !lowerUrl.contains(term)) {
                return false;
            }
        }
        return true;
    }

    private static int countNonFolderDescendantsLocked(Node folder, Set<Long> visited) {
        if (!visited.add(folder.id)) {
            return 0;
        }
        int total = 0;
        for (Long childId : folder.children) {
            Node child = sNodes.get(childId);
            if (child == null) {
                continue;
            }
            if (child.isFolder) {
                total += countNonFolderDescendantsLocked(child, visited);
            } else {
                total++;
            }
        }
        return total;
    }

    private static boolean isSelfOrDescendantLocked(long ancestorId, long candidateId) {
        long cursor = candidateId;
        int guard = 0;
        while (cursor > 0L && guard++ < 512) {
            if (cursor == ancestorId) {
                return true;
            }
            Node n = sNodes.get(cursor);
            if (n == null || n.parentId == cursor) {
                break;
            }
            cursor = n.parentId;
        }
        return false;
    }

    private static Node resolveWritableParentLocked(long parentId) {
        if (parentId != ROOT_ID) {
            Node candidate = sNodes.get(parentId);
            if (candidate != null && candidate.isFolder) {
                return candidate;
            }
        }
        return sNodes.get(MOBILE_ID);
    }

    private static int clampIndex(int index, int size) {
        if (index < 0) {
            return 0;
        }
        return Math.min(index, size);
    }

    private static void removeSubtreeLocked(Node node, Set<Long> visited) {
        if (!visited.add(node.id)) {
            return;
        }
        sNodes.remove(node.id);
        if (!node.isFolder) {
            unindexUrlLocked(node.url, node.id);
            return;
        }
        for (Long childId : new ArrayList<>(node.children)) {
            Node child = sNodes.get(childId);
            if (child != null) {
                removeSubtreeLocked(child, visited);
            }
        }
        node.children.clear();
    }

    private static void indexUrlLocked(String url, long id) {
        if (url == null || url.isEmpty()) {
            return;
        }
        List<Long> list = sUrlIndex.get(url);
        if (list == null) {
            list = new ArrayList<>(1);
            sUrlIndex.put(url, list);
        }
        if (!list.contains(id)) {
            list.add(id);
        }
    }

    private static void unindexUrlLocked(String url, long id) {
        if (url == null || url.isEmpty()) {
            return;
        }
        List<Long> list = sUrlIndex.get(url);
        if (list != null) {
            list.remove(Long.valueOf(id));
            if (list.isEmpty()) {
                sUrlIndex.remove(url);
            }
        }
    }

    private static void ensureTreePresentLocked() {
        if (!sNodes.containsKey(ROOT_ID) || !sNodes.containsKey(MOBILE_ID)) {
            resetDefaultTreeLocked();
        }
    }

    private static void resetDefaultTreeLocked() {
        sNodes.clear();
        sUrlIndex.clear();
        long now = System.currentTimeMillis();
        Node root = new Node(ROOT_ID, -1L, BASE_FOLDER_TITLE, "", true, false, now, 0L);
        Node mobile = new Node(MOBILE_ID, ROOT_ID, BASE_FOLDER_TITLE, "", true, false, now, 0L);
        root.children.add(MOBILE_ID);
        sNodes.put(ROOT_ID, root);
        sNodes.put(MOBILE_ID, mobile);
        sNextId = 3L;
    }

    private static void persistLocked() {
        if (sBatchDepth > 0) {
            sDirtyInBatch = true;
            return;
        }
        saveToDiskLocked();
    }

    private static boolean loadFromDiskLocked() {
        if (sStoreFile == null || !sStoreFile.exists() || !sStoreFile.isFile()) {
            return false;
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (FileInputStream fis = new FileInputStream(sStoreFile)) {
                byte[] buf = new byte[4096];
                int read;
                while ((read = fis.read(buf)) >= 0) {
                    baos.write(buf, 0, read);
                }
            }
            String jsonStr = new String(baos.toByteArray(), StandardCharsets.UTF_8);
            JSONObject rootJson = new JSONObject(jsonStr);
            JSONArray nodesArr = rootJson.optJSONArray("nodes");
            if (nodesArr == null) {
                return false;
            }

            sNodes.clear();
            sUrlIndex.clear();

            long maxId = MOBILE_ID;
            Map<Long, List<Long>> pendingChildren = new LinkedHashMap<>();
            for (int i = 0; i < nodesArr.length(); i++) {
                JSONObject obj = nodesArr.optJSONObject(i);
                if (obj == null) {
                    continue;
                }
                long id = obj.optLong("id", -1L);
                if (id <= 0L) {
                    continue;
                }
                long parentId = obj.optLong("parentId", id == ROOT_ID ? -1L : MOBILE_ID);
                boolean isFolder = obj.optBoolean("isFolder", false);
                boolean isEditable = id != ROOT_ID && id != MOBILE_ID;
                String title = obj.optString("title", "");
                String url = isFolder ? "" : obj.optString("url", "");
                long dateAdded = obj.optLong("dateAdded", 0L);
                long dateLastOpened = obj.optLong("dateLastOpened", 0L);
                if (id == ROOT_ID || id == MOBILE_ID) {
                    isFolder = true;
                    title = BASE_FOLDER_TITLE;
                    parentId = (id == ROOT_ID) ? -1L : ROOT_ID;
                }
                Node node = new Node(id, parentId, title, url, isFolder, isEditable, dateAdded, dateLastOpened);
                sNodes.put(id, node);
                if (!isFolder) {
                    indexUrlLocked(url, id);
                } else {
                    JSONArray ch = obj.optJSONArray("children");
                    List<Long> childList = new ArrayList<>();
                    if (ch != null) {
                        for (int j = 0; j < ch.length(); j++) {
                            long cid = ch.optLong(j, -1L);
                            if (cid > 0L) {
                                childList.add(cid);
                            }
                        }
                    }
                    pendingChildren.put(id, childList);
                }
                if (id > maxId) {
                    maxId = id;
                }
            }

            long now = System.currentTimeMillis();
            if (!sNodes.containsKey(ROOT_ID)) {
                sNodes.put(ROOT_ID, new Node(ROOT_ID, -1L, BASE_FOLDER_TITLE, "", true, false, now, 0L));
            }
            if (!sNodes.containsKey(MOBILE_ID)) {
                sNodes.put(MOBILE_ID, new Node(MOBILE_ID, ROOT_ID, BASE_FOLDER_TITLE, "", true, false, now, 0L));
            }

            for (Map.Entry<Long, List<Long>> entry : pendingChildren.entrySet()) {
                Node folder = sNodes.get(entry.getKey());
                if (folder == null || !folder.isFolder) {
                    continue;
                }
                for (Long cid : entry.getValue()) {
                    Node child = sNodes.get(cid);
                    if (child != null && cid != folder.id && !folder.children.contains(cid)) {
                        child.parentId = folder.id;
                        folder.children.add(cid);
                    }
                }
            }

            Node root = sNodes.get(ROOT_ID);
            if (!root.children.contains(MOBILE_ID)) {
                root.children.add(0, MOBILE_ID);
            }

            Node mobile = sNodes.get(MOBILE_ID);
            for (Node node : sNodes.values()) {
                if (node.id == ROOT_ID || node.id == MOBILE_ID) {
                    continue;
                }
                Node parent = sNodes.get(node.parentId);
                if (parent == null || !parent.isFolder || parent.id == ROOT_ID) {
                    node.parentId = MOBILE_ID;
                    if (!mobile.children.contains(node.id)) {
                        mobile.children.add(node.id);
                    }
                } else if (!parent.children.contains(node.id)) {
                    parent.children.add(node.id);
                }
            }

            long storedNextId = rootJson.optLong("nextId", maxId + 1L);
            sNextId = Math.max(storedNextId, maxId + 1L);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to load incognito bookmarks store; resetting.", e);
            return false;
        }
    }

    private static void saveToDiskLocked() {
        if (sStoreFile == null || sTmpFile == null) {
            return;
        }
        try {
            JSONObject rootJson = new JSONObject();
            rootJson.put("version", 1);
            rootJson.put("nextId", sNextId);

            JSONArray nodesArr = new JSONArray();
            for (Node node : sNodes.values()) {
                JSONObject obj = new JSONObject();
                obj.put("id", node.id);
                obj.put("parentId", node.parentId);
                obj.put("title", node.title);
                obj.put("isFolder", node.isFolder);
                obj.put("dateAdded", node.dateAdded);
                obj.put("dateLastOpened", node.dateLastOpened);
                if (node.isFolder) {
                    JSONArray ch = new JSONArray();
                    for (Long cid : node.children) {
                        ch.put(cid);
                    }
                    obj.put("children", ch);
                } else {
                    obj.put("url", node.url);
                }
                nodesArr.put(obj);
            }
            rootJson.put("nodes", nodesArr);

            byte[] data = rootJson.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(sTmpFile, false)) {
                fos.write(data);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Exception ignored) {
                }
            }
            if (!sTmpFile.renameTo(sStoreFile)) {
                try (FileOutputStream fos = new FileOutputStream(sStoreFile, false)) {
                    fos.write(data);
                    fos.flush();
                    try {
                        fos.getFD().sync();
                    } catch (Exception ignored) {
                    }
                }
                //noinspection ResultOfMethodCallIgnored
                sTmpFile.delete();
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to save incognito bookmarks store.", e);
        }
    }

    private static long[] toLongArray(List<Long> list) {
        long[] arr = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            arr[i] = list.get(i);
        }
        return arr;
    }
}
