package com.winlator;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.widget.ZoomImageView;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A basic image viewer for the File Manager: zoom, pan, and swipe through the images of the folder. */
public class ImageViewerActivity extends AppCompatActivity {
    public static final String EXTRA_PATH = "path";
    public static final Set<String> EXTENSIONS = new HashSet<>(Arrays.asList(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif", "ico"));

    private static volatile boolean deletedAny;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final ArrayList<File> images = new ArrayList<>();
    private int index;
    private int generation;
    private ZoomImageView imageView;
    private ImageView transitionView;
    private View topBar;
    private View bottomBar;
    private TextView title;
    private TextView counter;

    public static boolean consumeDeleted() {
        if (!deletedAny) return false;
        deletedAny = false;
        return true;
    }

    public static boolean isImage(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ENGLISH));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.image_viewer_activity);
        String path = getIntent().getStringExtra(EXTRA_PATH);
        if (path == null) {
            finish();
            return;
        }
        File file = new File(path);
        File[] siblings = file.getParentFile() != null ? file.getParentFile().listFiles((dir, name) -> isImage(name) && !name.startsWith(".")) : null;
        if (siblings != null) images.addAll(Arrays.asList(siblings));
        if (!images.contains(file)) images.add(file);
        images.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        index = images.indexOf(file);

        imageView = findViewById(R.id.IVImage);
        transitionView = findViewById(R.id.IVTransition);
        topBar = findViewById(R.id.LLTopBar);
        bottomBar = findViewById(R.id.LLBottomBar);
        title = findViewById(R.id.TVTitle);
        counter = findViewById(R.id.TVCounter);
        findViewById(R.id.BTBack).setOnClickListener((v) -> finish());
        findViewById(R.id.BTRemove).setOnClickListener((v) -> confirmDeleteCurrent());
        imageView.setListener(new ZoomImageView.Listener() {
            @Override
            public void onTap() {
                int nextVis = topBar.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE;
                topBar.setVisibility(nextVis);
                bottomBar.setVisibility(nextVis);
            }

            @Override
            public void onSwipe(int direction) {
                int next = index + direction;
                if (next >= 0 && next < images.size()) {
                    index = next;
                    show(direction);
                }
            }
        });
        show(0);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        loader.shutdownNow();
        stopAnimation();
    }

    private void stopAnimation() {
        Drawable drawable = imageView != null ? imageView.getDrawable() : null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && drawable instanceof AnimatedImageDrawable) ((AnimatedImageDrawable)drawable).stop();
    }

    private void confirmDeleteCurrent() {
        if (index < 0 || index >= images.size()) return;
        final File target = images.get(index);
        ContentDialog.confirm(this, getString(R.string.files_delete_one, target.getName()), () -> {
            if (!target.delete() && target.exists()) {
                AppUtils.showToast(this, R.string.files_operation_failed);
                return;
            }
            deletedAny = true;
            images.remove(index);
            if (images.isEmpty()) {
                finish();
                return;
            }
            int dir = index < images.size() ? 1 : -1;
            if (index >= images.size()) index = images.size() - 1;
            show(dir);
        });
    }

    private void show(final int slideDirection) {
        final File file = images.get(index);
        title.setText(file.getName());
        counter.setText((index + 1) + " / " + images.size());
        final int current = ++generation;
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        // Decode at up to twice the screen size: sharp when zoomed, without loading huge images whole.
        final int maxSize = Math.max(metrics.widthPixels, metrics.heightPixels) * 2;
        loader.execute(() -> {
            Drawable drawable = decode(file, maxSize);
            runOnUiThread(() -> {
                if (current != generation || isFinishing()) return;
                Drawable outgoing = imageView.getDrawable();
                stopAnimation();
                if (drawable == null) {
                    imageView.setImageDrawable(null);
                    AppUtils.showToast(this, R.string.image_viewer_cannot_open);
                    return;
                }
                int width = imageView.getWidth();
                imageView.animate().cancel();
                transitionView.animate().cancel();
                if (slideDirection != 0 && outgoing != null && width > 0) {
                    float dir = slideDirection > 0 ? 1f : -1f;
                    transitionView.setImageDrawable(outgoing);
                    transitionView.setTranslationX(0f);
                    transitionView.setAlpha(1f);
                    transitionView.setVisibility(View.VISIBLE);

                    imageView.setImageDrawable(drawable);
                    imageView.setTranslationX(dir * width);
                    imageView.setAlpha(0.85f);

                    DecelerateInterpolator interp = new DecelerateInterpolator(1.5f);
                    transitionView.animate()
                        .translationX(-dir * width)
                        .alpha(0.35f)
                        .setDuration(220)
                        .setInterpolator(interp)
                        .withEndAction(() -> {
                            transitionView.setVisibility(View.GONE);
                            transitionView.setImageDrawable(null);
                        })
                        .start();
                    imageView.animate()
                        .translationX(0f)
                        .alpha(1f)
                        .setDuration(220)
                        .setInterpolator(interp)
                        .start();
                }
                else {
                    transitionView.setVisibility(View.GONE);
                    transitionView.setImageDrawable(null);
                    imageView.setTranslationX(0f);
                    imageView.setAlpha(1f);
                    imageView.setImageDrawable(drawable);
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && drawable instanceof AnimatedImageDrawable) ((AnimatedImageDrawable)drawable).start();
            });
        });
    }

    private Drawable decode(File file, int maxSize) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return ImageDecoder.decodeDrawable(ImageDecoder.createSource(file), (decoder, info, source) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    int largest = Math.max(w, h);
                    if (largest > maxSize) decoder.setTargetSize(w * maxSize / largest, h * maxSize / largest);
                });
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), options);
            int sample = 1;
            while (Math.max(options.outWidth, options.outHeight) / (sample * 2) >= maxSize) sample *= 2;
            options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), options);
            return bitmap != null ? new BitmapDrawable(getResources(), bitmap) : null;
        }
        catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }
}
