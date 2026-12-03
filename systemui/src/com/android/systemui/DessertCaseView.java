package com.android.systemui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.util.AttributeSet;
import android.util.Property;
import android.util.SparseArray;
import android.view.View;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.AnticipateOvershootInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/**
 * Factory screensaver grid: cells are filled with randomly scaled/rotated pastries, each cell
 * juggles to a new slot every 2 s. Ported from {@code DessertCaseView} with the support-library
 * constant replaced by {@code 0xff000000}.
 */
public class DessertCaseView extends FrameLayout {
    private static final String TAG = "DessertCaseView";
    private static final int DELAY = 2000;
    private static final int DURATION = 500;
    private static final float PROB_2X = 0.33f;
    private static final float PROB_3X = 0.1f;
    private static final float PROB_4X = 0.01f;
    private static final float SCALE = 0.25f;
    private static final int START_DELAY = 5000;
    private static final int TAG_POS = 33554433;
    private static final int TAG_SPAN = 33554434;

    private static final int[] PASTRIES = {R.drawable.dessert_kitkat, R.drawable.dessert_android};
    private static final int[] RARE_PASTRIES = {
            R.drawable.dessert_cupcake, R.drawable.dessert_donut, R.drawable.dessert_eclair,
            R.drawable.dessert_froyo, R.drawable.dessert_gingerbread, R.drawable.dessert_honeycomb,
            R.drawable.dessert_ics, R.drawable.dessert_jellybean};
    private static final int[] XRARE_PASTRIES = {
            R.drawable.dessert_petitfour, R.drawable.dessert_donutburger,
            R.drawable.dessert_flan, R.drawable.dessert_keylimepie};
    private static final int[] XXRARE_PASTRIES = {
            R.drawable.dessert_zombiegingerbread, R.drawable.dessert_dandroid,
            R.drawable.dessert_jandycane};
    private static final int NUM_PASTRIES =
            PASTRIES.length + RARE_PASTRIES.length + XRARE_PASTRIES.length + XXRARE_PASTRIES.length;

    private static final float[] MASK = {
            0f, 0f, 0f, 0f, 255f,
            0f, 0f, 0f, 0f, 255f,
            0f, 0f, 0f, 0f, 255f,
            1f, 0f, 0f, 0f, 0f};
    private static final float[] ALPHA_MASK = {
            0f, 0f, 0f, 0f, 255f,
            0f, 0f, 0f, 0f, 255f,
            0f, 0f, 0f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f};

    private final float[] hsv = {0f, 1f, 0.85f};
    private final SparseArray<Drawable> mDrawables = new SparseArray<Drawable>(NUM_PASTRIES);
    private final Set<Point> mFreeList = new HashSet<Point>();
    private final Handler mHandler = new Handler();
    private final HashSet<View> tmpSet = new HashSet<View>();
    private final Runnable mJuggle = new Runnable() {
        @Override
        public void run() {
            int n = getChildCount();
            if (n > 0) {
                View child = getChildAt((int) (Math.random() * n));
                place(child, true);
            }
            fillFreeList();
            if (mStarted) {
                mHandler.postDelayed(mJuggle, DELAY);
            }
        }
    };

    private int mCellSize;
    private View[] mCells;
    private int mColumns;
    private int mRows;
    private int mWidth;
    private int mHeight;
    private boolean mStarted;

    public DessertCaseView(Context context) {
        this(context, null);
    }

    public DessertCaseView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public DessertCaseView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        Resources res = getResources();
        mCellSize = res.getDimensionPixelSize(R.dimen.dessert_case_cell_size);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        if (mCellSize < 512) {
            opts.inSampleSize = 2;
        }
        opts.inMutable = true;
        Bitmap loaded = null;
        int[][] lists = {PASTRIES, RARE_PASTRIES, XRARE_PASTRIES, XXRARE_PASTRIES};
        for (int[] list : lists) {
            for (int resid : list) {
                opts.inBitmap = loaded;
                loaded = BitmapFactory.decodeResource(res, resid, opts);
                if (loaded == null) {
                    continue;
                }
                BitmapDrawable d = new BitmapDrawable(res, convertToAlphaMask(loaded));
                d.setColorFilter(new ColorMatrixColorFilter(ALPHA_MASK));
                d.setBounds(0, 0, mCellSize, mCellSize);
                mDrawables.append(resid, d);
            }
        }
    }

    private static Bitmap convertToAlphaMask(Bitmap b) {
        Bitmap a = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ALPHA_8);
        Canvas c = new Canvas(a);
        Paint pt = new Paint();
        pt.setColorFilter(new ColorMatrixColorFilter(MASK));
        c.drawBitmap(b, 0f, 0f, pt);
        return a;
    }

    public void start() {
        if (!mStarted) {
            mStarted = true;
            fillFreeList(DELAY);
        }
        mHandler.postDelayed(mJuggle, START_DELAY);
    }

    public void stop() {
        mStarted = false;
        mHandler.removeCallbacks(mJuggle);
    }

    private int pick(int[] a) {
        return a[(int) (Math.random() * a.length)];
    }

    private <T> T pick(SparseArray<T> sa) {
        return sa.valueAt((int) (Math.random() * sa.size()));
    }

    private int randomColor() {
        hsv[0] = irand(0, 12) * 30f;
        return Color.HSVToColor(hsv);
    }

    @Override
    protected synchronized void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (mWidth == w && mHeight == h) {
            return;
        }
        boolean wasStarted = mStarted;
        if (wasStarted) {
            stop();
        }
        mWidth = w;
        mHeight = h;
        mCells = null;
        removeAllViewsInLayout();
        mFreeList.clear();
        mRows = mHeight / mCellSize;
        mColumns = mWidth / mCellSize;
        mCells = new View[mRows * mColumns];
        setScaleX(SCALE);
        setScaleY(SCALE);
        setTranslationX((mWidth - (mCellSize * mColumns)) * 0.5f * SCALE);
        setTranslationY((mHeight - (mCellSize * mRows)) * 0.5f * SCALE);
        for (int j = 0; j < mRows; j++) {
            for (int i = 0; i < mColumns; i++) {
                mFreeList.add(new Point(i, j));
            }
        }
        if (wasStarted) {
            start();
        }
    }

    public void fillFreeList() {
        fillFreeList(DURATION);
    }

    public synchronized void fillFreeList(int animationLen) {
        Context ctx = getContext();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(mCellSize, mCellSize);
        while (!mFreeList.isEmpty()) {
            Point pt = mFreeList.iterator().next();
            mFreeList.remove(pt);
            int i = pt.x;
            int j = pt.y;
            if (mCells[(mColumns * j) + i] != null) {
                continue;
            }
            final ImageView v = new ImageView(ctx);
            v.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    place(v, true);
                    postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            fillFreeList();
                        }
                    }, 250L);
                }
            });
            v.setBackgroundColor(randomColor());
            float which = frand();
            Drawable d;
            if (which < 5e-4f) {
                d = mDrawables.get(pick(XXRARE_PASTRIES));
            } else if (which < 0.005f) {
                d = mDrawables.get(pick(XRARE_PASTRIES));
            } else if (which < 0.5f) {
                d = mDrawables.get(pick(RARE_PASTRIES));
            } else if (which < 0.7f) {
                d = mDrawables.get(pick(PASTRIES));
            } else {
                d = null;
            }
            if (d != null) {
                v.getOverlay().add(d);
            }
            lp.height = mCellSize;
            lp.width = mCellSize;
            addView(v, lp);
            place(v, pt, false);
            if (animationLen > 0) {
                float s = (Integer) v.getTag(TAG_SPAN);
                v.setScaleX(0.5f * s);
                v.setScaleY(0.5f * s);
                v.setAlpha(0f);
                v.animate().withLayer().scaleX(s).scaleY(s).alpha(1f).setDuration(animationLen);
            }
        }
    }

    public void place(View v, boolean animate) {
        place(v, new Point(irand(0, mColumns), irand(0, mRows)), animate);
    }

    private Animator.AnimatorListener makeHardwareLayerListener(final View v) {
        return new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animator) {
                v.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                v.buildLayer();
            }

            @Override
            public void onAnimationEnd(Animator animator) {
                v.setLayerType(View.LAYER_TYPE_NONE, null);
            }
        };
    }

    public synchronized void place(View v, Point pt, boolean animate) {
        int i = pt.x;
        int j = pt.y;
        float rnd = frand();
        if (v.getTag(TAG_POS) != null) {
            for (Point oc : getOccupied(v)) {
                mFreeList.add(oc);
                mCells[(oc.y * mColumns) + oc.x] = null;
            }
        }
        int scale = 1;
        if (rnd < PROB_4X) {
            if (i < mColumns - 3 && j < mRows - 3) {
                scale = 4;
            }
        } else if (rnd < PROB_3X) {
            if (i < mColumns - 2 && j < mRows - 2) {
                scale = 3;
            }
        } else if (rnd < PROB_2X && i != mColumns - 1 && j != mRows - 1) {
            scale = 2;
        }
        v.setTag(TAG_POS, pt);
        v.setTag(TAG_SPAN, Integer.valueOf(scale));
        tmpSet.clear();
        for (Point oc : getOccupied(v)) {
            View squatter = mCells[(oc.y * mColumns) + oc.x];
            if (squatter != null) {
                tmpSet.add(squatter);
            }
        }
        for (Iterator<View> it = tmpSet.iterator(); it.hasNext(); ) {
            final View squatter = it.next();
            for (Point sq : getOccupied(squatter)) {
                mFreeList.add(sq);
                mCells[(sq.y * mColumns) + sq.x] = null;
            }
            if (squatter != v) {
                squatter.setTag(TAG_POS, null);
                if (animate) {
                    squatter.animate().withLayer().scaleX(0.5f).scaleY(0.5f).alpha(0f)
                            .setDuration(DURATION)
                            .setInterpolator(new AccelerateInterpolator())
                            .setListener(new Animator.AnimatorListener() {
                                @Override
                                public void onAnimationStart(Animator animator) {
                                }

                                @Override
                                public void onAnimationEnd(Animator animator) {
                                    removeView(squatter);
                                }

                                @Override
                                public void onAnimationCancel(Animator animator) {
                                }

                                @Override
                                public void onAnimationRepeat(Animator animator) {
                                }
                            }).start();
                } else {
                    removeView(squatter);
                }
            }
        }
        for (Point oc : getOccupied(v)) {
            mCells[(oc.y * mColumns) + oc.x] = v;
            mFreeList.remove(oc);
        }
        float rot = irand(0, 4) * 90f;
        if (animate) {
            v.bringToFront();
            AnimatorSet set1 = new AnimatorSet();
            set1.playTogether(
                    ObjectAnimator.ofFloat(v, View.SCALE_X, scale),
                    ObjectAnimator.ofFloat(v, View.SCALE_Y, scale));
            set1.setInterpolator(new AnticipateOvershootInterpolator());
            set1.setDuration(DURATION);
            AnimatorSet set2 = new AnimatorSet();
            set2.playTogether(
                    ObjectAnimator.ofFloat(v, View.ROTATION, rot),
                    ObjectAnimator.ofFloat(v, View.X, (mCellSize * i) + (((scale - 1) * mCellSize) / 2)),
                    ObjectAnimator.ofFloat(v, View.Y, (mCellSize * j) + (((scale - 1) * mCellSize) / 2)));
            set2.setInterpolator(new DecelerateInterpolator());
            set2.setDuration(DURATION);
            set1.addListener(makeHardwareLayerListener(v));
            set1.start();
            set2.start();
        } else {
            v.setX((mCellSize * i) + (((scale - 1) * mCellSize) / 2));
            v.setY((mCellSize * j) + (((scale - 1) * mCellSize) / 2));
            v.setScaleX(scale);
            v.setScaleY(scale);
            v.setRotation(rot);
        }
    }

    private Point[] getOccupied(View v) {
        int scale = (Integer) v.getTag(TAG_SPAN);
        Point pt = (Point) v.getTag(TAG_POS);
        if (pt == null || scale == 0) {
            return new Point[0];
        }
        Point[] result = new Point[scale * scale];
        int p = 0;
        for (int i = 0; i < scale; i++) {
            for (int j = 0; j < scale; j++) {
                result[p] = new Point(pt.x + i, pt.y + j);
                p++;
            }
        }
        return result;
    }

    static float frand() {
        return (float) Math.random();
    }

    static int irand(int a, int b) {
        return (int) ((frand() * (b - a)) + a);
    }

    public static class RescalingContainer extends FrameLayout {
        private float mDarkness;
        private DessertCaseView mView;

        public RescalingContainer(Context context) {
            super(context);
            setSystemUiVisibility(5638);
        }

        public void setView(DessertCaseView v) {
            addView(v);
            mView = v;
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            float w = right - left;
            float h = bottom - top;
            int w2 = (int) ((w / SCALE) / 2f);
            int h2 = (int) ((h / SCALE) / 2f);
            int cx = (int) (left + (0.5f * w));
            int cy = (int) (top + (0.5f * h));
            mView.layout(cx - w2, cy - h2, cx + w2, cy + h2);
        }

        public void setDarkness(float p) {
            mDarkness = p;
            int x = (int) (255f * p);
            setBackgroundColor((x << 24) & 0xff000000);
        }

        public float getDarkness() {
            return mDarkness;
        }
    }
}
