package com.winlator;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.winlator.contentdialog.ContentDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.FileUtils;
import com.winlator.core.NetDrives;
import com.winlator.core.PreloaderDialog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A plain text editor for the File Manager: keeps the file's encoding, byte order mark and line endings.
 * A file on a share is downloaded to the app cache, edited there, and uploaded on every save.
 */
public class TextEditorActivity extends AppCompatActivity {
    public static final String EXTRA_PATH = "path";
    /** For a file on a share: the server's name in the server list, with EXTRA_PATH = "share/dir/name". */
    public static final String EXTRA_SERVER = "server";
    public static final long MAX_SIZE = 4 * 1024 * 1024;
    private static final int MENU_SAVE = 1;
    private static final int MENU_WRAP = 2;

    private static volatile boolean savedAny;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    /** The file being edited; for a file on a share, its copy in the app cache. */
    private File file;
    private String remotePath;
    private NetDrives.Server server;
    private NetDrives netDrives;
    /** The file on the share as last read or written here, to notice changes made by others. */
    private NetDrives.Item remoteState;
    private PreloaderDialog preloaderDialog;
    private EditText editText;
    private Charset charset = StandardCharsets.UTF_8;
    private byte[] bom = new byte[0];
    private boolean crlf;
    private boolean loaded;
    private boolean modified;
    private boolean wrap;

    /** True once after files were saved, so the file list can refresh their size and date. */
    public static boolean consumeSaved() {
        if (!savedAny) return false;
        savedAny = false;
        return true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.text_editor_activity);
        String path = getIntent().getStringExtra(EXTRA_PATH);
        if (path == null) {
            finish();
            return;
        }
        preloaderDialog = new PreloaderDialog(this);
        String serverName = getIntent().getStringExtra(EXTRA_SERVER);
        if (serverName == null) file = new File(path);
        else {
            for (NetDrives.Server s : NetDrives.loadServers()) {
                if (s.name.equals(serverName)) {
                    server = s;
                    break;
                }
            }
            if (server == null) {
                AppUtils.showToast(this, R.string.text_editor_cannot_open);
                finish();
                return;
            }
            remotePath = path;
            netDrives = new NetDrives(this);
            File dir = new File(getCacheDir(), "remote-edit/" + System.currentTimeMillis());
            file = new File(dir, path.substring(path.lastIndexOf('/') + 1));
        }

        Toolbar toolbar = findViewById(R.id.Toolbar);
        toolbar.setTitle(file.getName());
        setSupportActionBar(toolbar);
        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) {
            actionBar.setDisplayHomeAsUpEnabled(true);
            actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_back);
        }
        Drawable navIcon = toolbar.getNavigationIcon();
        if (navIcon != null) navIcon.setTint(Color.WHITE);
        Drawable overflowIcon = toolbar.getOverflowIcon();
        if (overflowIcon != null) overflowIcon.setTint(Color.WHITE);

        wrap = getPreferences(MODE_PRIVATE).getBoolean("wrap", true);
        editText = findViewById(R.id.ETText);
        editText.setTypeface(Typeface.MONOSPACE);
        editText.setEnabled(false);
        applyWrap();
        editText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (loaded && !modified) {
                    modified = true;
                    updateTitle();
                }
            }
        });
        load();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (preloaderDialog != null) preloaderDialog.close();
        if (netDrives != null) {
            final File dir = file.getParentFile();
            worker.execute(() -> {
                netDrives.stop();
                FileUtils.delete(dir);
            });
        }
        worker.shutdown();
    }

    private String remoteParent() {
        int slash = remotePath.lastIndexOf('/');
        return slash >= 0 ? remotePath.substring(0, slash) : "";
    }

    private void download() throws IOException, NetDrives.NetException {
        File dir = file.getParentFile();
        // Copies left behind when the app was killed while editing.
        FileUtils.delete(dir.getParentFile());
        if (!dir.mkdirs()) throw new IOException("cannot create " + dir);
        remoteState = netDrives.stat(server, remotePath);
        if (remoteState == null || remoteState.isDir) throw new NetDrives.NetException(getString(R.string.text_editor_not_found));
        if (remoteState.size > MAX_SIZE) throw new IOException("too large");
        netDrives.copySmallFile(NetDrives.serverFs(server, remoteParent()), NetDrives.localFs(dir), file.getName());
    }

    private void load() {
        if (netDrives != null) preloaderDialog.show(R.string.files_downloading);
        worker.execute(() -> {
            String text = null;
            String error = null;
            try {
                if (netDrives != null) download();
                if (file.length() > MAX_SIZE) throw new IOException("too large");
                text = decode(Files.readAllBytes(file.toPath()));
            }
            catch (NetDrives.NetException e) {
                error = e.getMessage();
            }
            catch (IOException | RuntimeException e) {
                text = null;
            }
            final String result = text;
            final String message = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                preloaderDialog.close();
                if (message != null) {
                    ContentDialog dialog = new ContentDialog(this);
                    dialog.setMessage(getString(R.string.files_network_error, message));
                    dialog.setOnDismissListener((d) -> finish());
                    dialog.show();
                    return;
                }
                if (result == null) {
                    AppUtils.showToast(this, R.string.text_editor_cannot_open);
                    finish();
                    return;
                }
                editText.setText(result);
                editText.setEnabled(true);
                loaded = true;
                updateTitle();
            });
        });
    }

    /** Picks the encoding: BOM, else strict UTF-8, else Shift-JIS, else Windows-1252. */
    private String decode(byte[] data) {
        int offset = 0;
        if (data.length >= 3 && (data[0] & 0xff) == 0xef && (data[1] & 0xff) == 0xbb && (data[2] & 0xff) == 0xbf) {
            charset = StandardCharsets.UTF_8;
            offset = 3;
        }
        else if (data.length >= 2 && (data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xfe) {
            charset = StandardCharsets.UTF_16LE;
            offset = 2;
        }
        else if (data.length >= 2 && (data[0] & 0xff) == 0xfe && (data[1] & 0xff) == 0xff) {
            charset = StandardCharsets.UTF_16BE;
            offset = 2;
        }
        bom = new byte[offset];
        System.arraycopy(data, 0, bom, 0, offset);

        String text;
        if (offset > 0) text = new String(data, offset, data.length - offset, charset);
        else {
            text = tryDecode(data, StandardCharsets.UTF_8);
            if (text == null && Charset.isSupported("Shift_JIS")) text = tryDecode(data, Charset.forName("Shift_JIS"));
            if (text == null) {
                charset = Charset.forName("windows-1252");
                text = new String(data, charset);
            }
        }
        crlf = text.contains("\r\n");
        return crlf ? text.replace("\r\n", "\n") : text;
    }

    private String tryDecode(byte[] data, Charset candidate) {
        CharsetDecoder decoder = candidate.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer chars = decoder.decode(ByteBuffer.wrap(data));
            charset = candidate;
            return chars.toString();
        }
        catch (CharacterCodingException e) {
            return null;
        }
    }

    private void updateTitle() {
        ActionBar actionBar = getSupportActionBar();
        if (actionBar == null) return;
        actionBar.setTitle((modified ? "* " : "") + file.getName());
        actionBar.setSubtitle(charset.displayName() + (bom.length > 0 ? " BOM" : "") + " · " + (crlf ? "CRLF" : "LF"));
    }

    private void applyWrap() {
        editText.setHorizontallyScrolling(!wrap);
    }

    private void save(Runnable afterwards) {
        if (!loaded) return;
        String text = editText.getText().toString();
        if (!charset.newEncoder().canEncode(text)) {
            // e.g. emoji in a Shift-JIS file: offer UTF-8 rather than losing characters.
            ContentDialog.confirm(this, getString(R.string.text_editor_save_as_utf8, charset.displayName()), () -> {
                charset = StandardCharsets.UTF_8;
                bom = new byte[0];
                save(afterwards);
            });
            return;
        }
        final byte[] data = (crlf ? text.replace("\n", "\r\n") : text).getBytes(charset);
        final byte[] prefix = bom;
        if (netDrives != null) {
            upload(prefix, data, false, afterwards);
            return;
        }
        worker.execute(() -> {
            boolean ok;
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(prefix);
                out.write(data);
                ok = true;
            }
            catch (IOException e) {
                ok = false;
            }
            final boolean success = ok;
            runOnUiThread(() -> {
                if (!success) {
                    AppUtils.showToast(this, R.string.text_editor_save_failed);
                    return;
                }
                onSaved(afterwards);
            });
        });
    }

    private void onSaved(Runnable afterwards) {
        savedAny = true;
        modified = false;
        updateTitle();
        AppUtils.showToast(this, R.string.text_editor_saved);
        if (afterwards != null) afterwards.run();
    }

    /** Saves to the share; asks first when the file there changed since it was opened (unless overwrite). */
    private void upload(byte[] prefix, byte[] data, boolean overwrite, Runnable afterwards) {
        preloaderDialog.show(R.string.text_editor_saving);
        worker.execute(() -> {
            String error = null;
            boolean conflict = false;
            try {
                if (!overwrite) {
                    NetDrives.Item now = netDrives.stat(server, remotePath);
                    conflict = now == null || now.size != remoteState.size || now.modified != remoteState.modified;
                }
                if (!conflict) {
                    File dir = file.getParentFile();
                    // Android may have cleared the app cache meanwhile.
                    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
                    try (FileOutputStream out = new FileOutputStream(file)) {
                        out.write(prefix);
                        out.write(data);
                    }
                    netDrives.copySmallFile(NetDrives.localFs(dir), NetDrives.serverFs(server, remoteParent()), file.getName());
                    NetDrives.Item now = netDrives.stat(server, remotePath);
                    if (now == null || now.size != prefix.length + data.length) throw new IOException(getString(R.string.text_editor_save_failed));
                    remoteState = now;
                }
            }
            catch (NetDrives.NetException | IOException e) {
                error = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            final String message = error;
            final boolean changed = conflict;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                preloaderDialog.close();
                if (message != null) ContentDialog.alert(this, getString(R.string.files_network_error, message), null);
                else if (changed) ContentDialog.confirm(this, R.string.text_editor_changed_on_server, () -> upload(prefix, data, true, afterwards));
                else onSaved(afterwards);
            });
        });
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, MENU_SAVE, 0, R.string.save).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS | MenuItem.SHOW_AS_ACTION_WITH_TEXT);
        menu.add(0, MENU_WRAP, 0, R.string.text_editor_word_wrap).setCheckable(true).setChecked(wrap);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == android.R.id.home) {
            onBackPressed();
            return true;
        }
        if (id == MENU_SAVE) {
            save(null);
            return true;
        }
        if (id == MENU_WRAP) {
            wrap = !wrap;
            item.setChecked(wrap);
            getPreferences(MODE_PRIVATE).edit().putBoolean("wrap", wrap).apply();
            applyWrap();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public void onBackPressed() {
        if (!modified) {
            super.onBackPressed();
            return;
        }
        ContentDialog.confirm(this, R.string.text_editor_unsaved, this::finish);
    }
}
