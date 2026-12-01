package fr.video.mobile;

import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.text.Collator;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class DownloadLibrary {
    static final String RELATIVE_PATH = Environment.DIRECTORY_DOWNLOADS + "/Video Android/";
    private static final int BACKGROUND = 0xff0f141d;
    private static final int PANEL = 0xff192332;
    private static final int TEXT = 0xfff2f5fc;
    private static final int MUTED = 0xffa8b5c9;
    private static final int ACCENT = 0xffaeeb70;

    record Entry(Uri uri, String title, List<Uri> subtitles, String mime, long size, long added) {}
    private record Download(Uri uri, String name, String mime, long size, long added) {}
    private record Folder(String id, String name) {}
    private record Deletion(Set<Uri> removed, String message) {}
    private static final Folder ALL = new Folder("", "Toutes les vidéos");
    private static final Folder INBOX = new Folder("inbox", "Sans dossier");
    private static final String FOLDER_PREFIX = "folder:";
    private static final String VIDEO_PREFIX = "video:";
    private static final String[] SORT_OPTIONS = {"Plus récentes", "Titre (A à Z)", "Taille décroissante"};
    private static final ExecutorService MEDIASTORE_WORK = Executors.newSingleThreadExecutor();

    private final Context context;
    private final Consumer<Entry> onPlay;
    private final SharedPreferences folders;
    private final Collator names = Collator.getInstance(Locale.FRENCH);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService previews = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(24), new ThreadPoolExecutor.DiscardOldestPolicy());
    private final LruCache<Uri, Bitmap> thumbnails = new LruCache<>(40);
    private final Set<Uri> deleting = new HashSet<>();
    private final Set<Uri> selected = new HashSet<>();
    private final LinearLayout folderBar;
    private final LinearLayout sortBar;
    private final LinearLayout selectionBar;
    private final Button selectButton;
    private final TextView selectionCount;
    private final Button selectAll;
    private final Button moveSelected;
    private final Button deleteSelected;
    private boolean selecting;
    private final LinearLayout root;
    private final TextView count;
    private final TextView emptyTitle;
    private final TextView emptyBody;
    private final TextView retry;
    private final Button folderPicker;
    private final Button manageFolder;
    private final Button sortPicker;
    private final LibraryAdapter adapter = new LibraryAdapter();
    private String currentFolder;
    private int sortOrder;
    private List<Entry> downloads;
    private int refreshGeneration;
    private volatile boolean closed;

    DownloadLibrary(Context context, Consumer<Entry> onPlay) {
        this.context = context;
        this.onPlay = onPlay;
        folders = context.getSharedPreferences("download_folders", Context.MODE_PRIVATE);
        currentFolder = folders.getString("view", ALL.id());
        sortOrder = Math.max(0, Math.min(SORT_OPTIONS.length - 1, folders.getInt("sort", 0)));
        names.setStrength(Collator.PRIMARY);
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BACKGROUND);

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(16), dp(16), dp(16), dp(8));
        TextView title = label("Téléchargements", TEXT, 28, true);
        title.setAccessibilityHeading(true);
        LinearLayout titleLine = new LinearLayout(context);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        titleLine.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        selectButton = action("Sélectionner", () -> setSelecting(true));
        titleLine.addView(selectButton, new LinearLayout.LayoutParams(-2, dp(48)));
        header.addView(titleLine);
        folderBar = new LinearLayout(context);
        folderBar.setGravity(Gravity.CENTER_VERTICAL);
        folderPicker = action("", this::chooseFolder);
        folderBar.addView(folderPicker, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button create = action("+ Dossier", () -> editFolder(null, null));
        create.setContentDescription("Nouveau dossier");
        folderBar.addView(create, new LinearLayout.LayoutParams(-2, dp(48)));
        manageFolder = action("⋮", this::manageFolder);
        manageFolder.setContentDescription("Gérer le dossier");
        folderBar.addView(manageFolder, new LinearLayout.LayoutParams(dp(48), dp(48)));
        header.addView(folderBar);

        sortBar = new LinearLayout(context);
        sortBar.setGravity(Gravity.CENTER_VERTICAL);
        count = label("Chargement…", MUTED, 14, false);
        sortBar.addView(count, new LinearLayout.LayoutParams(0, -2, 1));
        sortPicker = action("", this::chooseSort);
        sortBar.addView(sortPicker, new LinearLayout.LayoutParams(-2, dp(48)));
        header.addView(sortBar);

        selectionBar = new LinearLayout(context);
        selectionBar.setOrientation(LinearLayout.VERTICAL);
        LinearLayout selectionHeading = new LinearLayout(context);
        selectionHeading.setGravity(Gravity.CENTER_VERTICAL);
        selectionCount = label("", TEXT, 14, true);
        selectionCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        selectionHeading.addView(selectionCount, new LinearLayout.LayoutParams(0, -2, 1));
        Button done = action("Quitter", () -> clearSelection());
        done.setContentDescription("Quitter la sélection");
        selectionHeading.addView(done, new LinearLayout.LayoutParams(-2, dp(48)));
        selectionBar.addView(selectionHeading);
        LinearLayout selectionActions = new LinearLayout(context);
        selectAll = action("Tout", this::toggleAll);
        moveSelected = action("Déplacer", () -> chooseDestination(selectedEntries()));
        deleteSelected = action("Supprimer", () -> confirmDeleteVideos(selectedEntries()));
        for (Button button : new Button[]{selectAll, moveSelected, deleteSelected}) {
            selectionActions.addView(button, new LinearLayout.LayoutParams(0, dp(48), 1));
        }
        selectionBar.addView(selectionActions);
        header.addView(selectionBar);
        root.addView(header);
        updateFolderControls();
        updateSelection();

        FrameLayout body = new FrameLayout(context);
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        ListView list = new ListView(context);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setPadding(dp(16), dp(4), dp(16), dp(12));
        list.setClipToPadding(false);
        list.setAdapter(adapter);
        list.setItemsCanFocus(true);
        list.setOnItemClickListener((parent, view, position, id) -> openEntry(adapter.getItem(position)));
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            selectEntry(adapter.getItem(position));
            return true;
        });
        body.addView(list, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout empty = new LinearLayout(context);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setPadding(dp(24), dp(22), dp(24), dp(22));
        empty.setBackground(rounded(PANEL, 20));
        emptyTitle = label("Chargement de la bibliothèque…", TEXT, 18, true);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyBody = label("", MUTED, 14, false);
        emptyBody.setGravity(Gravity.CENTER);
        emptyBody.setPadding(0, dp(8), 0, 0);
        empty.addView(emptyTitle);
        empty.addView(emptyBody);
        retry = label("Réessayer", ACCENT, 14, true);
        retry.setGravity(Gravity.CENTER);
        retry.setMinHeight(dp(48));
        retry.setOnClickListener(view -> refresh());
        retry.setVisibility(View.GONE);
        empty.addView(retry, new LinearLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams emptyLayout = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        emptyLayout.setMargins(dp(16), dp(10), dp(16), 0);
        body.addView(empty, emptyLayout);
        list.setEmptyView(empty);
    }

    View view() {
        return root;
    }

    void refresh() {
        if (closed) return;
        int generation = ++refreshGeneration;
        MEDIASTORE_WORK.execute(() -> {
            if (closed) return;
            try {
                List<Entry> entries = queryDownloads();
                main.post(() -> showDownloads(generation, entries));
            } catch (RuntimeException error) {
                main.post(() -> showDownloads(generation, null));
            }
        });
    }

    void close() {
        closed = true;
        previews.shutdownNow();
        main.removeCallbacksAndMessages(null);
        thumbnails.evictAll();
    }

    private List<Entry> queryDownloads() {
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String[] columns = {MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.MIME_TYPE, MediaStore.Downloads.SIZE, MediaStore.Downloads.DATE_ADDED};
        String selection = MediaStore.Downloads.RELATIVE_PATH + " IN (?, ?) AND "
            + MediaStore.Downloads.IS_PENDING + " = 0";
        String[] paths = {RELATIVE_PATH, RELATIVE_PATH.substring(0, RELATIVE_PATH.length() - 1)};
        String order = MediaStore.Downloads.DATE_ADDED + " DESC, " + MediaStore.Downloads._ID + " DESC";
        List<Download> videos = new ArrayList<>();
        List<Download> subtitles = new ArrayList<>();
        try (Cursor cursor = context.getContentResolver().query(collection, columns, selection, paths, order)) {
            if (cursor == null) throw new IllegalStateException("Collection de téléchargements indisponible");
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (name == null) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                String mime = cursor.getString(2);
                Download file = new Download(ContentUris.withAppendedId(collection, cursor.getLong(0)),
                    name, mime, cursor.getLong(3), cursor.getLong(4));
                if (lower.endsWith(".vtt") || lower.endsWith(".srt")) {
                    subtitles.add(file);
                } else if (videoMime(mime, lower) != null) {
                    videos.add(file);
                }
            }
        }

        Map<String, List<Uri>> byStem = new HashMap<>();
        for (Download video : videos) byStem.put(stem(video.name()), new ArrayList<>());
        for (Download subtitle : subtitles) {
            String key = stem(subtitle.name());
            List<Uri> attached = byStem.get(key);
            if (attached == null) attached = byStem.get(key.replaceFirst("\\.\\d+$", ""));
            if (attached != null) attached.add(subtitle.uri());
        }
        List<Entry> result = new ArrayList<>();
        for (Download video : videos) {
            String stem = stem(video.name());
            String title = displayTitle(stem);
            result.add(new Entry(video.uri(), title.isEmpty() ? stem : title, byStem.get(stem),
                videoMime(video.mime(), video.name().toLowerCase(Locale.ROOT)), video.size(), video.added()));
        }
        return result;
    }

    static String displayTitle(String name) {
        return name.replaceFirst(" \\d{8}-\\d{6}-\\d{3}(?:-[0-9a-f]{8})?$", "")
            .replaceFirst("(?i)\\s+(?:[|•–-]\\s*)?Anime[- ]Sama\\b.*$", "").trim();
    }

    private static String stem(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String videoMime(String mime, String lowerName) {
        if (mime != null && mime.startsWith("video/")) return mime;
        if (lowerName.endsWith(".mp4")) return "video/mp4";
        if (lowerName.endsWith(".webm")) return "video/webm";
        if (lowerName.endsWith(".ts")) return "video/mp2t";
        return null;
    }

    private void showDownloads(int generation, List<Entry> entries) {
        if (closed || generation != refreshGeneration) return;
        downloads = entries;
        if (entries == null) {
            count.setText("Bibliothèque indisponible");
            emptyTitle.setText("Impossible de charger les vidéos");
            emptyBody.setText("Réessaie pour actualiser la bibliothèque.");
            retry.setVisibility(View.VISIBLE);
            adapter.entries = Collections.emptyList();
            setSelecting(false);
            return;
        }
        renderFolder();
    }

    private void renderFolder() {
        updateFolderControls();
        if (downloads == null) return;
        Map<String, ?> assignments = folders.getAll();
        List<Entry> entries = new ArrayList<>();
        for (Entry entry : downloads) {
            String assigned = assignedFolder(entry, assignments);
            if (ALL.id().equals(currentFolder) || currentFolder.equals(assigned)) entries.add(entry);
        }
        switch (sortOrder) {
            case 1 -> entries.sort((a, b) -> names.compare(a.title(), b.title()));
            case 2 -> entries.sort(Comparator.comparingLong(Entry::size).reversed());
            default -> { }
        }
        int size = entries.size();
        count.setText(size == 1 ? "1 vidéo" : size + " vidéos");
        boolean all = ALL.id().equals(currentFolder);
        emptyTitle.setText(all ? "Aucune vidéo enregistrée" : "Ce dossier est vide");
        emptyBody.setText(all ? "Les vidéos téléchargées depuis l’application apparaîtront ici."
            : "Ouvre Toutes les vidéos et touche ⋮ à côté d’une vidéo pour la déplacer.");
        retry.setVisibility(View.GONE);
        adapter.entries = entries;
        Set<Uri> visible = new HashSet<>();
        for (Entry entry : entries) if (!deleting.contains(entry.uri())) visible.add(entry.uri());
        selected.retainAll(visible);
        if (selecting && visible.isEmpty()) selecting = false;
        updateSelection();
        adapter.notifyDataSetChanged();
    }

    boolean clearSelection() {
        if (!selecting) return false;
        setSelecting(false);
        return true;
    }

    private void setSelecting(boolean enabled) {
        selecting = enabled;
        if (!enabled) selected.clear();
        updateSelection();
        adapter.notifyDataSetChanged();
    }

    private void updateSelection() {
        int available = 0;
        for (Entry entry : adapter.entries) if (!deleting.contains(entry.uri())) available++;
        selectButton.setVisibility(!selecting && available > 0 ? View.VISIBLE : View.GONE);
        folderBar.setVisibility(selecting ? View.GONE : View.VISIBLE);
        sortBar.setVisibility(selecting ? View.GONE : View.VISIBLE);
        selectionBar.setVisibility(selecting ? View.VISIBLE : View.GONE);
        int size = selected.size();
        selectionCount.setText(size == 1 ? "1 vidéo sélectionnée" : size + " vidéos sélectionnées");
        boolean all = available > 0 && size == available;
        selectAll.setText(all ? "Aucune" : "Tout");
        selectAll.setContentDescription(all ? "Tout désélectionner" : "Tout sélectionner");
        selectAll.setEnabled(available > 0);
        for (Button button : new Button[]{moveSelected, deleteSelected}) {
            button.setEnabled(size > 0);
            button.setAlpha(size > 0 ? 1f : 0.45f);
        }
    }

    private List<Entry> selectedEntries() {
        List<Entry> entries = new ArrayList<>();
        for (Entry entry : adapter.entries) {
            if (selected.contains(entry.uri()) && !deleting.contains(entry.uri())) entries.add(entry);
        }
        return entries;
    }

    private void toggleAll() {
        List<Entry> visible = new ArrayList<>();
        for (Entry entry : adapter.entries) if (!deleting.contains(entry.uri())) visible.add(entry);
        boolean all = visible.size() == selected.size();
        selected.clear();
        if (!all) for (Entry entry : visible) selected.add(entry.uri());
        setSelecting(true);
    }

    private void selectEntry(Entry entry) {
        if (deleting.contains(entry.uri())) return;
        if (!selected.add(entry.uri())) selected.remove(entry.uri());
        setSelecting(true);
    }

    private void openEntry(Entry entry) {
        if (selecting) selectEntry(entry);
        else if (!deleting.contains(entry.uri())) onPlay.accept(entry);
    }

    private Button action(String value, Runnable onClick) {
        Button button = action(value);
        button.setOnClickListener(view -> onClick.run());
        return button;
    }

    private Button action(String value) {
        Button button = new Button(context, null, android.R.attr.borderlessButtonStyle);
        button.setAllCaps(false);
        button.setTextColor(ACCENT);
        button.setTextSize(14);
        button.setSingleLine(true);
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setText(value);
        return button;
    }

    private void updateFolderControls() {
        Folder chosen = selectedFolder();
        currentFolder = chosen.id();
        folderPicker.setText(chosen.name() + " ▾");
        folderPicker.setContentDescription("Choisir un dossier. " + chosen.name());
        manageFolder.setVisibility(isCustom(chosen) ? View.VISIBLE : View.GONE);
        sortPicker.setText(SORT_OPTIONS[sortOrder] + " ▾");
        sortPicker.setContentDescription("Trier les vidéos. " + SORT_OPTIONS[sortOrder]);
    }

    private Folder selectedFolder() {
        if (INBOX.id().equals(currentFolder)) return INBOX;
        if (ALL.id().equals(currentFolder)) return ALL;
        String name = folders.getString(FOLDER_PREFIX + currentFolder, null);
        return name == null ? ALL : new Folder(currentFolder, name);
    }

    private List<Folder> customFolders() {
        List<Folder> result = new ArrayList<>();
        for (Map.Entry<String, ?> pref : folders.getAll().entrySet()) {
            if (pref.getKey().startsWith(FOLDER_PREFIX) && pref.getValue() instanceof String name) {
                result.add(new Folder(pref.getKey().substring(FOLDER_PREFIX.length()), name));
            }
        }
        result.sort((a, b) -> names.compare(a.name(), b.name()));
        return result;
    }

    private void chooseFolder() {
        List<Folder> choices = new ArrayList<>();
        choices.add(ALL);
        choices.add(INBOX);
        choices.addAll(customFolders());
        new AlertDialog.Builder(context).setTitle("Choisir un dossier")
            .setSingleChoiceItems(folderLabels(choices), folderIndex(choices, currentFolder), (dialog, index) -> {
                selectFolder(choices.get(index));
                dialog.dismiss();
            }).setNegativeButton("Annuler", null).show();
    }

    private void chooseSort() {
        new AlertDialog.Builder(context).setTitle("Trier par")
            .setSingleChoiceItems(SORT_OPTIONS, sortOrder, (dialog, index) -> {
                sortOrder = index;
                folders.edit().putInt("sort", index).apply();
                renderFolder();
                dialog.dismiss();
            }).setNegativeButton("Annuler", null).show();
    }

    private void selectFolder(Folder folder) {
        clearSelection();
        currentFolder = folder.id();
        folders.edit().putString("view", currentFolder).apply();
        renderFolder();
    }

    private void manageFolder() {
        Folder folder = selectedFolder();
        if (!isCustom(folder)) return;
        new AlertDialog.Builder(context).setTitle(folder.name())
            .setItems(new String[]{"Renommer", "Supprimer le dossier"}, (dialog, selection) -> {
                if (selection == 0) editFolder(folder, null);
                else confirmDelete(folder);
            }).setNegativeButton("Annuler", null).show();
    }

    private void confirmDelete(Folder folder) {
        new AlertDialog.Builder(context).setTitle("Supprimer ce dossier ?")
            .setMessage("Ses vidéos seront déplacées dans Sans dossier.")
            .setPositiveButton("Supprimer", (dialog, which) -> {
                SharedPreferences.Editor update = folders.edit().remove(FOLDER_PREFIX + folder.id());
                for (Map.Entry<String, ?> pref : folders.getAll().entrySet()) {
                    if (pref.getKey().startsWith(VIDEO_PREFIX) && folder.id().equals(pref.getValue())) {
                        update.remove(pref.getKey());
                    }
                }
                update.apply();
                selectFolder(ALL);
            }).setNegativeButton("Annuler", null).show();
    }

    private void editFolder(Folder folder, List<Entry> toMove) {
        boolean creating = folder == null;
        EditText input = new EditText(context);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(45)});
        input.setHint("Nom du dossier");
        if (!creating) {
            input.setText(folder.name());
            input.selectAll();
        }
        FrameLayout container = new FrameLayout(context);
        container.setPadding(dp(22), dp(8), dp(22), 0);
        container.addView(input, new FrameLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(context).setTitle(creating ? "Nouveau dossier" : "Renommer le dossier")
            .setView(container).setPositiveButton(creating ? "Créer" : "Renommer", null)
            .setNegativeButton("Annuler", null).create();
        dialog.setOnShowListener(visible -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String name = input.getText().toString().trim();
                if (name.isEmpty()) {
                    input.setError("Indique un nom de dossier");
                    return;
                }
                List<Folder> existing = customFolders();
                existing.add(ALL);
                existing.add(INBOX);
                for (Folder other : existing) {
                    if ((creating || !other.id().equals(folder.id())) && names.compare(name, other.name()) == 0) {
                        input.setError("Ce nom est déjà utilisé");
                        return;
                    }
                }
                String id = creating ? UUID.randomUUID().toString() : folder.id();
                Folder destination = new Folder(id, name);
                folders.edit().putString(FOLDER_PREFIX + id, name).apply();
                if (toMove != null) assign(toMove, destination);
                else selectFolder(destination);
                dialog.dismiss();
            });
            input.requestFocus();
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void chooseDestination(List<Entry> entries) {
        if (entries.isEmpty()) return;
        List<Folder> choices = new ArrayList<>();
        choices.add(INBOX);
        choices.addAll(customFolders());
        int checked = entries.size() == 1
            ? folderIndex(choices, assignedFolder(entries.get(0), folders.getAll())) : -1;
        String heading = entries.size() == 1 ? "Déplacer la vidéo" : "Déplacer " + entries.size() + " vidéos";
        new AlertDialog.Builder(context).setTitle(heading)
            .setSingleChoiceItems(folderLabels(choices), checked, (dialog, index) -> {
                assign(entries, choices.get(index));
                dialog.dismiss();
            }).setNeutralButton("Nouveau dossier", (dialog, which) -> editFolder(null, entries))
            .setNegativeButton("Annuler", null).show();
    }

    private void videoActions(Entry entry) {
        if (deleting.contains(entry.uri())) return;
        WatchHistory.State history = WatchHistory.read(context, entry.uri());
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (!history.watched()) {
            labels.add("Marquer comme vu");
            actions.add(() -> {
                WatchHistory.complete(context, entry.uri(), history.durationMs());
                adapter.notifyDataSetChanged();
            });
        } else {
            labels.add("Marquer comme non vu");
            actions.add(() -> {
                WatchHistory.reset(context, entry.uri());
                adapter.notifyDataSetChanged();
            });
        }
        if (history.watched() || history.positionMs() > 0) {
            labels.add("Recommencer");
            actions.add(() -> {
                if (history.watched()) WatchHistory.complete(context, entry.uri(), history.durationMs());
                else WatchHistory.reset(context, entry.uri());
                adapter.notifyDataSetChanged();
                openEntry(entry);
            });
        }
        List<Entry> onlyEntry = Collections.singletonList(entry);
        labels.add("Déplacer vers un dossier");
        actions.add(() -> chooseDestination(onlyEntry));
        labels.add("Supprimer la vidéo");
        actions.add(() -> confirmDeleteVideos(onlyEntry));
        new AlertDialog.Builder(context).setTitle(entry.title())
            .setItems(labels.toArray(new String[0]), (dialog, action) -> actions.get(action).run())
            .setNegativeButton("Annuler", null).show();
    }

    private void confirmDeleteVideos(List<Entry> entries) {
        if (entries.isEmpty()) return;
        String heading = entries.size() == 1 ? "Supprimer « " + entries.get(0).title() + " » ?"
            : "Supprimer " + entries.size() + " vidéos ?";
        boolean hasSubtitles = entries.stream().anyMatch(entry -> !entry.subtitles().isEmpty());
        String files = entries.size() == 1 ? "Le fichier vidéo sera supprimé définitivement."
            : "Les fichiers vidéo seront supprimés définitivement.";
        if (hasSubtitles) files += " Les sous-titres seront supprimés s’ils ne sont utilisés par aucune autre vidéo.";
        new AlertDialog.Builder(context).setTitle(heading)
            .setMessage(files)
            .setPositiveButton("Supprimer", (dialog, which) -> deleteVideos(entries))
            .setNegativeButton("Annuler", null).show();
    }

    private void deleteVideos(List<Entry> entries) {
        if (closed) return;
        List<Entry> toDelete = new ArrayList<>();
        for (Entry entry : entries) if (deleting.add(entry.uri())) toDelete.add(entry);
        if (toDelete.isEmpty()) return;
        setSelecting(false);
        MEDIASTORE_WORK.execute(() -> {
            Deletion result = removeVideoFiles(toDelete);
            main.post(() -> {
                if (closed) return;
                for (Entry entry : toDelete) {
                    deleting.remove(entry.uri());
                }
                for (Uri uri : result.removed()) thumbnails.remove(uri);
                if (downloads != null) {
                    downloads.removeIf(entry -> result.removed().contains(entry.uri()));
                    renderFolder();
                }
                refresh();
                Toast.makeText(context, result.message(), Toast.LENGTH_LONG).show();
            });
        });
    }

    private Deletion removeVideoFiles(List<Entry> entries) {
        var resolver = context.getContentResolver();
        Set<Uri> removed = new HashSet<>();
        Set<Uri> removedSubtitles = new HashSet<>();
        SharedPreferences.Editor changes = folders.edit();
        for (Entry entry : entries) {
            try {
                if (resolver.delete(entry.uri(), null, null) == 0) continue;
                removed.add(entry.uri());
                removedSubtitles.addAll(entry.subtitles());
                changes.remove(videoKey(entry));
            } catch (RuntimeException ignored) {
                // Keep the file's folder assignment and continue with the remaining videos.
            }
        }
        changes.apply();
        for (Uri uri : removed) WatchHistory.reset(context, uri);
        boolean subtitlesFailed = false;
        if (!removedSubtitles.isEmpty()) {
            try {
                for (Entry other : queryDownloads()) removedSubtitles.removeAll(other.subtitles());
                for (Uri subtitle : removedSubtitles) {
                    try {
                        resolver.delete(subtitle, null, null);
                    } catch (RuntimeException error) {
                        subtitlesFailed = true;
                    }
                }
            } catch (RuntimeException error) {
                // Without the remaining library, do not risk removing a shared subtitle.
                subtitlesFailed = true;
            }
        }
        if (removed.isEmpty()) {
            return new Deletion(removed, entries.size() == 1 ? "Impossible de supprimer la vidéo."
                : "Aucune vidéo n’a pu être supprimée.");
        }
        int removedCount = removed.size();
        String message = removedCount == 1 ? "1 vidéo supprimée." : removedCount + " vidéos supprimées.";
        if (removedCount < entries.size()) message += " Certaines suppressions ont échoué.";
        if (subtitlesFailed) message += " Certains fichiers de sous-titres ont été conservés.";
        return new Deletion(removed, message);
    }

    private void assign(List<Entry> entries, Folder destination) {
        SharedPreferences.Editor change = folders.edit();
        for (Entry entry : entries) {
            if (deleting.contains(entry.uri())) continue;
            if (isCustom(destination)) change.putString(videoKey(entry), destination.id());
            else change.remove(videoKey(entry));
        }
        change.apply();
        clearSelection();
        renderFolder();
        String moved = entries.size() == 1 ? "Vidéo déplacée" : entries.size() + " vidéos déplacées";
        Toast.makeText(context, moved + " vers « " + destination.name() + " »", Toast.LENGTH_SHORT).show();
    }

    private static String assignedFolder(Entry entry, Map<String, ?> values) {
        Object assignment = values.get(videoKey(entry));
        if (assignment instanceof String id && values.containsKey(FOLDER_PREFIX + id)) return id;
        return INBOX.id();
    }

    private static String videoKey(Entry entry) {
        return VIDEO_PREFIX + entry.uri().getLastPathSegment() + ':' + entry.added();
    }

    private static boolean isCustom(Folder folder) {
        return !ALL.id().equals(folder.id()) && !INBOX.id().equals(folder.id());
    }

    private static String[] folderLabels(List<Folder> options) {
        return options.stream().map(Folder::name).toArray(String[]::new);
    }

    private static int folderIndex(List<Folder> options, String chosen) {
        for (int index = 0; index < options.size(); index++) {
            if (options.get(index).id().equals(chosen)) return index;
        }
        return -1;
    }

    private String details(Entry entry) {
        List<String> parts = new ArrayList<>();
        switch (entry.mime()) {
            case "video/mp4" -> parts.add("MP4");
            case "video/webm" -> parts.add("WebM");
            case "video/mp2t" -> parts.add("TS");
            default -> {}
        }
        if (entry.size() > 0) parts.add(Formatter.formatShortFileSize(context, entry.size()));
        if (entry.added() > 0) {
            parts.add(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(new Date(entry.added() * 1000)));
        }
        if (!entry.subtitles().isEmpty()) parts.add("Sous-titres");
        return String.join(" · ", parts);
    }

    private static String playbackTime(int millis) {
        int seconds = millis / 1000;
        int hours = seconds / 3600;
        if (hours > 0) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60);
        }
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private TextView label(String value, int color, int size, boolean bold) {
        TextView label = new TextView(context);
        label.setText(value);
        label.setTextColor(color);
        label.setTextSize(size);
        if (bold) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return label;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private final class LibraryAdapter extends BaseAdapter {
        private List<Entry> entries = Collections.emptyList();

        @Override public int getCount() { return entries.size(); }
        @Override public Entry getItem(int position) { return entries.get(position); }
        @Override public long getItemId(int position) { return ContentUris.parseId(getItem(position).uri()); }
        @Override public boolean hasStableIds() { return true; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = convertView instanceof Row recycled ? recycled : new Row();
            row.bind(getItem(position));
            return row;
        }
    }

    private final class Row extends LinearLayout {
        private final LinearLayout card;
        private final ImageView preview;
        private final TextView title;
        private final TextView meta;
        private final TextView watchStatus;
        private final ProgressBar watchBar;
        private final Button menu;
        private final CheckBox checkbox;

        Row() {
            super(context);
            setOrientation(VERTICAL);
            setPadding(0, 0, 0, dp(9));

            card = new LinearLayout(context);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setMinimumHeight(dp(96));
            card.setPadding(dp(10), dp(10), dp(12), dp(10));
            card.setBackground(new RippleDrawable(ColorStateList.valueOf(0x35aeeb70),
                rounded(PANEL, 16), null));
            addView(card, new LayoutParams(-1, -2));

            FrameLayout artwork = new FrameLayout(context);
            artwork.setBackground(rounded(0xff253345, 10));
            artwork.setClipToOutline(true);
            card.addView(artwork, new LayoutParams(dp(94), dp(64)));
            ImageView play = new ImageView(context);
            play.setImageResource(android.R.drawable.ic_media_play);
            play.setImageTintList(ColorStateList.valueOf(ACCENT));
            artwork.addView(play, new FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER));
            preview = new ImageView(context);
            preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
            preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            artwork.addView(preview, new FrameLayout.LayoutParams(-1, -1));

            LinearLayout copy = new LinearLayout(context);
            copy.setOrientation(VERTICAL);
            copy.setPadding(dp(12), 0, 0, 0);
            card.addView(copy, new LayoutParams(0, -2, 1));
            title = label("", TEXT, 15, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            copy.addView(title);
            meta = label("", MUTED, 12, false);
            meta.setPadding(0, dp(4), 0, 0);
            copy.addView(meta);
            watchStatus = label("", ACCENT, 12, true);
            watchStatus.setPadding(0, dp(4), 0, 0);
            copy.addView(watchStatus);
            watchBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
            watchBar.setMax(1000);
            watchBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
            watchBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xff3a4b60));
            watchBar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams bar = new LayoutParams(-1, dp(4));
            bar.topMargin = dp(4);
            copy.addView(watchBar, bar);
            menu = action("⋮");
            card.addView(menu, new LayoutParams(dp(48), dp(48)));
            checkbox = new CheckBox(context);
            checkbox.setButtonTintList(ColorStateList.valueOf(ACCENT));
            card.addView(checkbox, new LayoutParams(dp(48), dp(48)));
        }

        private void bindHistory(Uri uri) {
            WatchHistory.State history = WatchHistory.read(context, uri);
            if (!history.watched() && history.positionMs() == 0) {
                watchStatus.setVisibility(View.GONE);
                watchBar.setVisibility(View.GONE);
                return;
            }

            boolean resumable = history.positionMs() > 0;
            String badge = history.watched() ? "Vu" : "";
            if (resumable) {
                String resume = "Reprendre à " + playbackTime(history.positionMs());
                badge = history.watched() ? badge + " · " + resume : resume;
            }
            watchStatus.setText(badge);
            watchStatus.setVisibility(View.VISIBLE);
            int progress = resumable
                ? (int) (1000L * history.positionMs() / history.durationMs()) : 1000;
            watchBar.setProgress(progress);
            watchBar.setVisibility(View.VISIBLE);
        }

        void bind(Entry entry) {
            title.setText(entry.title());
            meta.setText(details(entry));
            bindHistory(entry.uri());
            boolean available = !deleting.contains(entry.uri());
            card.setOnClickListener(view -> openEntry(entry));
            card.setOnLongClickListener(view -> {
                selectEntry(entry);
                return true;
            });
            card.setAlpha(available ? 1f : 0.5f);
            menu.setVisibility(selecting ? View.GONE : View.VISIBLE);
            menu.setEnabled(available);
            menu.setContentDescription("Options pour « " + entry.title() + " »");
            menu.setOnClickListener(view -> videoActions(entry));
            checkbox.setVisibility(selecting ? View.VISIBLE : View.GONE);
            checkbox.setEnabled(available);
            checkbox.setChecked(selected.contains(entry.uri()));
            checkbox.setContentDescription("Sélectionner « " + entry.title() + " »");
            checkbox.setOnClickListener(view -> selectEntry(entry));
            Uri uri = entry.uri();
            preview.setTag(uri);
            Bitmap cached = thumbnails.get(uri);
            preview.setImageBitmap(cached);
            if (cached != null || closed) return;
            previews.execute(() -> {
                Bitmap bitmap;
                try {
                    bitmap = context.getContentResolver().loadThumbnail(uri, new Size(dp(118), dp(80)), null);
                } catch (IOException | RuntimeException error) {
                    return;
                }
                main.post(() -> {
                    if (closed) return;
                    thumbnails.put(uri, bitmap);
                    if (uri.equals(preview.getTag())) preview.setImageBitmap(bitmap);
                });
            });
        }
    }
}
