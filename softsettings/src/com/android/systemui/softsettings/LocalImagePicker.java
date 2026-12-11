package com.android.systemui.softsettings;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;
import com.android.systemui.ui.WallpaperView;

import java.io.File;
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
import java.util.concurrent.Executor;

/**
 * Built-in local image picker Activity (API 19 compatible, 1920x720 physical px, zero extra deps).
 *
 * <p>Scans {@link MediaStore.Images} plus every reachable volume—{@code Pictures}, {@code
 * Download}, {@code DCIM}, wallpapers folders, the card root and secondary SD/USB mounts
 * (up to 200 images, sorted by lastModified desc), displays a 3-column thumbnail grid with
 * sampled bitmaps to prevent OOM, and returns {@link #EXTRA_PATH}.
 */
public class LocalImagePicker extends Activity {

    private static final String TAG = "CarDeck.ImagePicker";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_PATH = "selected_path";
    private static final int MAX_IMAGES = 200;
    /** Visit cap for the multi-volume scan: a huge USB drive can never stall the picker. */
    private static final int SCAN_MAX_VISITS = 6000;
    private static final String[] EXCLUDED_DIR_NAMES = {
            "Android", "LOST.DIR", "cache", "code_cache", "obb", "data", "anr", "tombstones",
    };
    private int mScannedNodes;
    private static final int GRID_COLS = 3;
    private static final int THUMB_W = 360;
    private static final int THUMB_H = 176;
    private static final int TILE_H = 260 + 42;
    /** 4 MB bounded thumbnail cache (RGB_565 ~125 KB/thumb -> ~32 visible+adjacent thumbs). */
    private static final int THUMB_CACHE_MAX_BYTES = 4 * 1024 * 1024;

    private static final class ImageEntry {
        final String path;
        final String name;
        final long modifiedMs;

        ImageEntry(String path, String name, long modifiedMs) {
            this.path = path;
            this.name = name;
            this.modifiedMs = modifiedMs;
        }
    }

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Executor mExecutor = CarDeckBgPool.executor();
    private final LruCache<String, Bitmap> mThumbCache = new LruCache<String, Bitmap>(THUMB_CACHE_MAX_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value == null ? 0 : value.getRowBytes() * value.getHeight();
        }
    };
    private final List<ImageEntry> mEntries = new ArrayList<ImageEntry>();
    private volatile boolean mDestroyed;
    private final HashSet<String> mInFlightThumbs = new HashSet<String>();
    private final HashMap<String, TileHolder> mThumbWaiters = new HashMap<String, TileHolder>();
    private CarDeckTheme.Palette mPalette;
    private WallpaperView mWallpaper;
    private GridView mGridView;
    private ThumbAdapter mAdapter;
    private TextView mEmptyText;
    private TextView mStatusText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mPalette = CarDeckTheme.current(this);
        String title = getIntent() != null ? getIntent().getStringExtra(EXTRA_TITLE) : null;
        if (TextUtils.isEmpty(title)) {
            title = "选择本地图片";
        }
        setContentView(buildRoot(title));
        loadImagesAsync();
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        mMain.removeCallbacksAndMessages(null);
        Log.i(TAG, "MEM.imagepicker.cache=" + mThumbCache.size() + "B entries=" + mEntries.size());
        mThumbCache.evictAll();
        synchronized (mInFlightThumbs) {
            mInFlightThumbs.clear();
            mThumbWaiters.clear();
        }
        if (mWallpaper != null) {
            mWallpaper.release();
            mWallpaper = null;
        }
        super.onDestroy();
    }

    private View buildRoot(String titleText) {
        CarDeckTheme.Palette p = mPalette;
        FrameLayout root = new FrameLayout(this);

        mWallpaper = new WallpaperView(this);
        mWallpaper.applyTheme(p);
        root.addView(mWallpaper, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(36, 24, 36, 20);
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 0, 18, 0);
        header.setBackgroundDrawable(GlassSurface.forCard(p, GlassSurface.RADIUS_LARGE_CARD));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(p.textPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28);
        title.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        title.setIncludeFontPadding(false);
        titles.addView(title);

        mStatusText = new TextView(this);
        mStatusText.setText("正在扫描本地图片…");
        mStatusText.setTextColor(p.textSecondary);
        mStatusText.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16);
        mStatusText.setIncludeFontPadding(false);
        mStatusText.setPadding(0, 6, 0, 0);
        titles.addView(mStatusText);
        header.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView cancel = new TextView(this);
        cancel.setText("取消");
        cancel.setTextColor(p.textPrimary);
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_PX, 20);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(28, 0, 28, 0);
        cancel.setBackgroundDrawable(GlassSurface.forInset(p, GlassSurface.RADIUS_CAPSULE));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setResult(RESULT_CANCELED);
                finish();
            }
        });
        header.addView(cancel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 48));

        column.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 84));

        // Grid container card
        FrameLayout bodyCard = new FrameLayout(this);
        bodyCard.setPadding(20, 18, 20, 18);
        bodyCard.setBackgroundDrawable(GlassSurface.forCard(p, GlassSurface.RADIUS_LARGE_CARD));
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyLp.topMargin = 16;
        column.addView(bodyCard, bodyLp);

        mGridView = new GridView(this);
        mGridView.setNumColumns(GRID_COLS);
        mGridView.setHorizontalSpacing(14);
        mGridView.setVerticalSpacing(14);
        mGridView.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        mGridView.setVerticalScrollBarEnabled(true);
        mAdapter = new ThumbAdapter();
        mGridView.setAdapter(mAdapter);
        mGridView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < mEntries.size()) {
                    Intent data = new Intent();
                    data.putExtra(EXTRA_PATH, mEntries.get(position).path);
                    setResult(RESULT_OK, data);
                    finish();
                }
            }
        });
        bodyCard.addView(mGridView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mEmptyText = new TextView(this);
        mEmptyText.setText("未找到图片，请拷入 /sdcard/Pictures、/sdcard/Download、/sdcard/DCIM 或 U 盘根目录");
        mEmptyText.setTextColor(p.textSecondary);
        mEmptyText.setTextSize(TypedValue.COMPLEX_UNIT_PX, 22);
        mEmptyText.setGravity(Gravity.CENTER);
        mEmptyText.setVisibility(View.GONE);
        bodyCard.addView(mEmptyText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        return root;
    }

    private void loadImagesAsync() {
        mExecutor.execute(new Runnable() {
            @Override
            public void run() {
                long t0 = SystemClock.uptimeMillis();
                final List<ImageEntry> entries = scanLocalImages();
                final long elapsed = SystemClock.uptimeMillis() - t0;
                Log.i(TAG, "PERF.imagepicker.scan=" + elapsed + "ms count=" + entries.size());
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (mDestroyed) return;
                        renderGrid(entries);
                    }
                });
            }
        });
    }

    private List<ImageEntry> scanLocalImages() {
        Map<String, ImageEntry> byPath = new LinkedHashMap<String, ImageEntry>();
        // 1. MediaStore.Images
        Cursor cursor = null;
        try {
            ContentResolver cr = getContentResolver();
            String[] proj = {MediaStore.Images.Media.DATA, MediaStore.Images.Media.DATE_MODIFIED};
            cursor = cr.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj, null, null,
                    MediaStore.Images.Media.DATE_MODIFIED + " DESC");
            if (cursor != null) {
                while (cursor.moveToNext() && byPath.size() < MAX_IMAGES * 2) {
                    String path = cursor.getString(0);
                    if (TextUtils.isEmpty(path)) continue;
                    File f = new File(path);
                    if (f.isFile() && f.canRead() && isImageFile(f.getName())) {
                        long mod = f.lastModified();
                        if (mod <= 0) {
                            mod = cursor.getLong(1) * 1000L;
                        }
                        byPath.put(f.getAbsolutePath(), new ImageEntry(f.getAbsolutePath(), f.getName(), mod));
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "MediaStore query failed: " + t);
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }

        // 2. Direct directory scan across every reachable volume: known media folders, the card
        //    root, CarDeck folders, the online-wallpaper cache and secondary SD/USB volumes.
        mScannedNodes = 0;
        for (ScanRoot root : candidateImageRoots(getFilesDir())) {
            scanDirRecursive(root.dir, byPath, 0, root.maxDepth);
        }

        List<ImageEntry> list = new ArrayList<ImageEntry>(byPath.values());
        Collections.sort(list, new Comparator<ImageEntry>() {
            @Override
            public int compare(ImageEntry a, ImageEntry b) {
                if (b.modifiedMs != a.modifiedMs) {
                    return b.modifiedMs > a.modifiedMs ? 1 : -1;
                }
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        if (list.size() > MAX_IMAGES) {
            return new ArrayList<ImageEntry>(list.subList(0, MAX_IMAGES));
        }
        return list;
    }

    /** One directory to scan, with the depth its own tree deserves. */
    static final class ScanRoot {
        final File dir;
        final int maxDepth;

        ScanRoot(File dir, int maxDepth) {
            this.dir = dir;
            this.maxDepth = maxDepth;
        }
    }

    /**
     * Every directory a user may plausibly drop a picture into. Order matters only for the
     * final lastModified sort; duplicates are collapsed by canonical path so /sdcard and
     * /storage/emulated/0 never get walked twice.
     */
    static List<ScanRoot> candidateImageRoots(File appFilesDir) {
        List<ScanRoot> roots = new ArrayList<ScanRoot>();
        Set<String> seen = new HashSet<String>();
        File primary = Environment.getExternalStorageDirectory();

        // Known media folders: full depth, these are small.
        addScanRoot(roots, seen, new File(primary, "Pictures"), 4);
        addScanRoot(roots, seen, new File(primary, "Download"), 4);
        addScanRoot(roots, seen, new File(primary, "DCIM"), 4);
        addScanRoot(roots, seen, new File(primary, "Wallpapers"), 4);
        addScanRoot(roots, seen, new File(primary, "壁纸"), 4);
        addScanRoot(roots, seen, new File(primary, "CarDeck"), 3);
        addScanRoot(roots, seen, new File(primary, "Screenshots"), 3);
        // Card root: shallow, so images saved straight to /sdcard are found without walking
        // Android/data and app caches.
        addScanRoot(roots, seen, primary, 2);
        addScanRoot(roots, seen, new File("/sdcard"), 2);
        if (appFilesDir != null) {
            // Wallpapers previously saved from the online gallery are reusable as local ones.
            addScanRoot(roots, seen, new File(appFilesDir, "wallpapers"), 2);
        }

        // Secondary volumes: real SD card and USB sticks mount one level under /storage.
        File storage = new File("/storage");
        File[] volumes = safeListFiles(storage);
        if (volumes != null) {
            for (File volume : volumes) {
                String name = volume.getName();
                if (!volume.isDirectory() || "emulated".equals(name) || "self".equals(name)) {
                    continue;
                }
                addScanRoot(roots, seen, new File(volume, "Pictures"), 4);
                addScanRoot(roots, seen, new File(volume, "Download"), 4);
                addScanRoot(roots, seen, new File(volume, "DCIM"), 4);
                addScanRoot(roots, seen, volume, 2);
            }
        }
        return roots;
    }

    private static void addScanRoot(List<ScanRoot> roots, Set<String> seen, File dir, int maxDepth) {
        if (dir == null) return;
        String key;
        try {
            key = dir.getCanonicalPath();
        } catch (Throwable t) {
            key = dir.getAbsolutePath();
        }
        if (!seen.add(key)) return;
        if (dir.isDirectory() && dir.canRead()) {
            roots.add(new ScanRoot(dir, maxDepth));
        }
    }

    private static File[] safeListFiles(File dir) {
        try {
            return dir == null ? null : dir.listFiles();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Directories that hold system/app bookkeeping, not user pictures. */
    private static boolean isExcludedDir(File dir) {
        String name = dir.getName();
        if (name.startsWith(".")) return true;
        for (String excluded : EXCLUDED_DIR_NAMES) {
            if (excluded.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private void scanDirRecursive(File dir, Map<String, ImageEntry> out, int depth, int maxDepth) {
        if (dir == null || depth > maxDepth) return;
        if (mScannedNodes >= SCAN_MAX_VISITS || out.size() >= MAX_IMAGES * 2) return;
        if (!dir.isDirectory()) return;
        File[] children;
        try {
            children = dir.listFiles();
        } catch (Throwable t) {
            return;
        }
        if (children == null) return;
        for (File child : children) {
            if (mScannedNodes >= SCAN_MAX_VISITS || out.size() >= MAX_IMAGES * 2) return;
            mScannedNodes++;
            if (child == null) continue;
            if (child.isDirectory()) {
                if (isExcludedDir(child)) continue;
                scanDirRecursive(child, out, depth + 1, maxDepth);
            } else if (child.isFile() && child.canRead() && isImageFile(child.getName())) {
                String abs = child.getAbsolutePath();
                if (!out.containsKey(abs)) {
                    out.put(abs, new ImageEntry(abs, child.getName(), child.lastModified()));
                }
            }
        }
    }

    static boolean isImageFile(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.US);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".bmp");
    }

    private void renderGrid(List<ImageEntry> entries) {
        mEntries.clear();
        mEntries.addAll(entries);
        if (mEntries.isEmpty()) {
            mStatusText.setText("未找到图片");
            mGridView.setVisibility(View.GONE);
            mEmptyText.setVisibility(View.VISIBLE);
            mAdapter.notifyDataSetChanged();
            return;
        }
        mStatusText.setText("共找到 " + mEntries.size() + " 张图片，点击即可选中");
        mEmptyText.setVisibility(View.GONE);
        mGridView.setVisibility(View.VISIBLE);
        mAdapter.notifyDataSetChanged();
    }

    private static final class TileHolder {
        final ImageView image;
        final TextView label;
        String boundPath;

        TileHolder(ImageView image, TextView label) {
            this.image = image;
            this.label = label;
        }
    }

    private final class ThumbAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return mEntries.size();
        }

        @Override
        public ImageEntry getItem(int position) {
            return mEntries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final TileHolder holder;
            if (convertView == null) {
                LinearLayout tile = new LinearLayout(LocalImagePicker.this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setPadding(8, 8, 8, 8);
                tile.setBackgroundDrawable(GlassSurface.forInset(mPalette, 14));
                tile.setLayoutParams(new GridView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, TILE_H));

                ImageView iv = new ImageView(LocalImagePicker.this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                GradientDrawable placeholder = new GradientDrawable();
                placeholder.setColor(mPalette.night ? 0x22FFFFFF : 0x22000000);
                placeholder.setCornerRadius(10);
                iv.setBackgroundDrawable(placeholder);
                tile.addView(iv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

                TextView label = new TextView(LocalImagePicker.this);
                label.setTextColor(mPalette.textSecondary);
                label.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15);
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                label.setPadding(4, 6, 4, 0);
                tile.addView(label, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                holder = new TileHolder(iv, label);
                tile.setTag(holder);
                convertView = tile;
            } else {
                holder = (TileHolder) convertView.getTag();
            }

            final ImageEntry entry = mEntries.get(position);
            holder.label.setText(entry.name);
            holder.boundPath = entry.path;

            Bitmap cached = mThumbCache.get(entry.path);
            if (cached != null && !cached.isRecycled()) {
                holder.image.setImageBitmap(cached);
            } else {
                holder.image.setImageBitmap(null);
                final String targetPath = entry.path;
                boolean submit;
                synchronized (mInFlightThumbs) {
                    mThumbWaiters.put(targetPath, holder);
                    submit = mInFlightThumbs.add(targetPath);
                }
                if (submit) {
                    mExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            boolean posted = false;
                            try {
                                if (mDestroyed) return;
                                final Bitmap bmp = decodeThumb(targetPath, THUMB_W, THUMB_H);
                                if (bmp == null) return;
                                posted = true;
                                mMain.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            if (!mDestroyed) {
                                                mThumbCache.put(targetPath, bmp);
                                                TileHolder waiting;
                                                synchronized (mInFlightThumbs) {
                                                    waiting = mThumbWaiters.get(targetPath);
                                                }
                                                if (waiting != null && targetPath.equals(waiting.boundPath)) {
                                                    waiting.image.setImageBitmap(bmp);
                                                }
                                            }
                                        } finally {
                                            synchronized (mInFlightThumbs) {
                                                mInFlightThumbs.remove(targetPath);
                                                mThumbWaiters.remove(targetPath);
                                            }
                                        }
                                    }
                                });
                            } finally {
                                if (!posted) {
                                    synchronized (mInFlightThumbs) {
                                        mInFlightThumbs.remove(targetPath);
                                        mThumbWaiters.remove(targetPath);
                                    }
                                }
                            }
                        }
                    });
                }
            }
            return convertView;
        }
    }

    private static Bitmap decodeThumb(String path, int reqW, int reqH) {
        return com.android.systemui.core.ui.CarDeckBitmapUtils.decodeSampledFile(
                path, reqW, reqH, Bitmap.Config.RGB_565, true);
    }
}
