package com.winlutus.translator;

import android.graphics.Bitmap;
import android.graphics.Rect;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * On-device ML Kit OCR fallback supporting Japanese, Chinese, Korean, and Latin scripts.
 */
public final class MlKitOcrEngine implements Closeable {
    private final String sourceLang;
    private final TextRecognizer recognizer;

    public MlKitOcrEngine(String sourceLang) {
        this.sourceLang = sourceLang != null ? sourceLang : "ja";
        if ("ja".equalsIgnoreCase(this.sourceLang)) {
            recognizer = TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build());
        }
        else if ("zh".equalsIgnoreCase(this.sourceLang)) {
            recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
        }
        else if ("ko".equalsIgnoreCase(this.sourceLang)) {
            recognizer = TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());
        }
        else {
            recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        }
    }

    public String getSourceLang() {
        return sourceLang;
    }

    public List<MeikiOcrEngine.TextBlock> recognizeFrame(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) return Collections.emptyList();
        try {
            InputImage image = InputImage.fromBitmap(bitmap, 0);
            Text result = Tasks.await(recognizer.process(image), 10, TimeUnit.SECONDS);
            List<MeikiOcrEngine.TextBlock> lines = new ArrayList<>();
            for (Text.TextBlock b : result.getTextBlocks()) {
                List<Text.Line> blockLines = b.getLines();
                if (blockLines != null && !blockLines.isEmpty()) {
                    for (Text.Line line : blockLines) {
                        String txt = line.getText().replace('\n', ' ').trim();
                        Rect box = line.getBoundingBox();
                        if (!txt.isEmpty() && box != null && box.width() > 2 && box.height() > 2) {
                            boolean vertical = box.height() > box.width() * 1.4f;
                            lines.add(new MeikiOcrEngine.TextBlock(new Rect(box), txt, vertical));
                        }
                    }
                }
                else {
                    String txt = b.getText().replace('\n', ' ').trim();
                    Rect box = b.getBoundingBox();
                    if (!txt.isEmpty() && box != null && box.width() > 2 && box.height() > 2) {
                        boolean vertical = box.height() > box.width() * 1.4f;
                        lines.add(new MeikiOcrEngine.TextBlock(new Rect(box), txt, vertical));
                    }
                }
            }
            return MeikiOcrEngine.groupNearbyLines(lines);
        }
        catch (Exception e) {
            return Collections.emptyList();
        }
    }

    @Override
    public void close() {
        try {
            recognizer.close();
        }
        catch (Exception ignored) {}
    }
}
