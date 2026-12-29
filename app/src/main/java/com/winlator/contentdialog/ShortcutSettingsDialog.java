package com.winlator.contentdialog;

import android.content.Context;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.Spinner;

import com.winlator.ContainerDetailFragment;
import com.winlator.R;
import com.winlator.GamesFragment;
import com.winlator.box64.Box64PresetManager;
import com.winlator.container.GraphicsDrivers;
import com.winlator.container.Shortcut;
import com.winlator.contents.ContentsManager;
import com.winlator.core.AppUtils;
import com.winlator.container.DXWrapperPicker;
import com.winlator.core.DefaultVersion;
import com.winlator.core.EnvVars;
import com.winlator.core.GameFolderScanner;
import com.winlator.container.GraphicsDriverPicker;
import com.winlator.core.GeneralComponents;
import com.winlator.core.StringUtils;
import com.winlator.core.WineInfo;
import com.winlator.core.WineUtils;
import com.winlator.fex.FEXPresetManager;
import com.winlator.inputcontrols.ControlsProfile;
import com.winlator.inputcontrols.InputControlsManager;
import com.winlator.widget.EnvVarsView;
import com.winlator.win32.WinVersions;
import com.winlator.winhandler.GamepadHandler;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class ShortcutSettingsDialog extends ContentDialog {
    private static final int SCREEN_SIZE_AUTO_POSITION = 1;
    private final GamesFragment fragment;
    private final Shortcut shortcut;
    private InputControlsManager inputControlsManager;

    public ShortcutSettingsDialog(GamesFragment fragment, Shortcut shortcut) {
        super(fragment.getContext(), R.layout.shortcut_settings_dialog);
        this.fragment = fragment;
        this.shortcut = shortcut;
        setTitle(shortcut.name);
        setIcon(R.drawable.icon_settings);
        Button btConfirm = findViewById(R.id.BTConfirm);
        if (btConfirm != null) btConfirm.setText(R.string.save);

        createContentView();
    }

    private void createContentView() {
        final Context context = fragment.getContext();
        inputControlsManager = new InputControlsManager(context);
        LinearLayout llContent = findViewById(R.id.LLContent);
        llContent.getLayoutParams().width = AppUtils.getPreferredDialogWidth(context);

        final EditText etName = findViewById(R.id.ETName);
        etName.setText(shortcut.name);

        final List<File> targetExeChoices = new ArrayList<>();
        final Spinner sTargetExe = findViewById(R.id.STargetExe);
        final View llTargetExe = findViewById(R.id.LLTargetExe);
        int initialExeIndex = -1;
        if (shortcut.path != null && !shortcut.path.isEmpty() && !shortcut.path.endsWith(".lnk") && !shortcut.path.contains("://")) {
            String unixPath = WineUtils.dosToUnixPath(shortcut.path, shortcut.container);
            File currentExe = !unixPath.isEmpty() ? new File(unixPath) : null;
            File gameRoot = GameFolderScanner.resolveGameRoot(currentExe);
            if (gameRoot != null && gameRoot.isDirectory()) {
                List<File> found = GameFolderScanner.listExecutables(gameRoot);
                if (currentExe != null && currentExe.isFile()) {
                    boolean present = false;
                    String curPath = currentExe.getAbsolutePath();
                    for (File f : found) {
                        if (f.getAbsolutePath().equalsIgnoreCase(curPath)) {
                            present = true;
                            break;
                        }
                    }
                    if (!present) targetExeChoices.add(currentExe);
                }
                targetExeChoices.addAll(found);

                if (!targetExeChoices.isEmpty()) {
                    String rootPrefix = gameRoot.getAbsolutePath();
                    if (!rootPrefix.endsWith("/")) rootPrefix += "/";
                    ArrayList<String> labels = new ArrayList<>();
                    String curPath = currentExe != null ? currentExe.getAbsolutePath() : "";
                    for (int i = 0; i < targetExeChoices.size(); i++) {
                        File f = targetExeChoices.get(i);
                        String abs = f.getAbsolutePath();
                        String rel = abs.startsWith(rootPrefix) ? abs.substring(rootPrefix.length()) : f.getName();
                        labels.add(rel);
                        if (abs.equalsIgnoreCase(curPath)) initialExeIndex = i;
                    }
                    sTargetExe.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, labels));
                    if (initialExeIndex >= 0) sTargetExe.setSelection(initialExeIndex, false);
                    llTargetExe.setVisibility(View.VISIBLE);
                }
            }
        }
        final int originalExeIndex = initialExeIndex;

        final EditText etExecArgs = findViewById(R.id.ETExecArgs);
        etExecArgs.setText(shortcut.getExtra("execArgs"));

        /* Auto: use the container's screen size, so the desktop still follows the game's resolution
         * the way it does for the container; any other entry is kept for this shortcut */
        final Spinner sScreenSize = findViewById(R.id.SScreenSize);
        ArrayList<String> screenSizes = new ArrayList<>(Arrays.asList(context.getResources().getStringArray(R.array.screen_size_entries)));
        screenSizes.add(SCREEN_SIZE_AUTO_POSITION, context.getString(R.string.auto)+" ("+shortcut.container.getScreenSize()+")");
        sScreenSize.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, screenSizes));
        String shortcutScreenSize = shortcut.getExtra("screenSize");
        if (!shortcutScreenSize.isEmpty()) ContainerDetailFragment.loadScreenSizeSpinner(getContentView(), shortcutScreenSize);
        else {
            ContainerDetailFragment.loadScreenSizeSpinner(getContentView(), shortcut.container.getScreenSize());
            sScreenSize.setSelection(SCREEN_SIZE_AUTO_POSITION, false);
        }
        ContainerDetailFragment.loadScreenOrientationSpinner(getContentView(), shortcut.getExtra("screenOrientation", shortcut.container.getScreenOrientation()));
        final CheckBox cbSwapResolution = findViewById(R.id.CBSwapResolution);
        String swapResExtra = shortcut.getExtra("swapResolution");
        cbSwapResolution.setChecked(!swapResExtra.isEmpty() ? swapResExtra.equals("true") : shortcut.container.isSwapResolution());

        final String oldGraphicsDriverConfig = shortcut.getExtra("graphicsDriverConfig", shortcut.container.getGraphicsDriverConfig());
        String selectedGraphicsDriver = shortcut.getExtra("graphicsDriver", shortcut.container.getGraphicsDriver());
        GraphicsDriverPicker graphicsDriverPicker = new GraphicsDriverPicker(findViewById(R.id.LLGraphicsDriver), selectedGraphicsDriver, oldGraphicsDriverConfig);

        String oldDXWrapperConfig = shortcut.getExtra("dxwrapperConfig", shortcut.container.getDXWrapperConfig());
        String selectedDXWrapper = shortcut.getExtra("dxwrapper", shortcut.container.getDXWrapper());
        DXWrapperPicker dxwrapperPicker = new DXWrapperPicker(findViewById(R.id.LLDXWrapper), graphicsDriverPicker, selectedDXWrapper, oldDXWrapperConfig);

        final Spinner sOpenGLRender = findViewById(R.id.SOpenGLRender);
        if (sOpenGLRender != null) {
            String useEGLExtra = shortcut.getExtra("useEGL");
            String defaultUseEGL = shortcut.container.getExtra("useEGL", "y");
            String effectiveUseEGL = !useEGLExtra.isEmpty() ? useEGLExtra : defaultUseEGL;
            sOpenGLRender.setSelection((effectiveUseEGL.equals("y") || effectiveUseEGL.equals("t") || effectiveUseEGL.equals("1")) ? 1 : 0);
        }

        findViewById(R.id.BTHelpDXWrapper).setOnClickListener((v) -> AppUtils.showHelpBox(context, v, R.string.dxwrapper_help_content));

        final Spinner sAudioDriver = findViewById(R.id.SAudioDriver);
        AppUtils.setSpinnerSelectionFromIdentifier(sAudioDriver, shortcut.getExtra("audioDriver", shortcut.container.getAudioDriver()));

        final View vAudioDriverConfig = findViewById(R.id.BTAudioDriverConfig);
        vAudioDriverConfig.setTag(shortcut.getExtra("audioDriverConfig", shortcut.container.getAudioDriverConfig()));
        vAudioDriverConfig.setOnClickListener((v) -> (new AudioDriverConfigDialog(v)).show());

        final CheckBox cbForceFullscreen = findViewById(R.id.CBForceFullscreen);
        cbForceFullscreen.setChecked(shortcut.getExtra("forceFullscreen", "0").equals("1"));

        final CheckBox cbStretchToScreen = findViewById(R.id.CBStretchToScreen);
        cbStretchToScreen.setChecked(shortcut.getExtra("stretchToScreen", "0").equals("1"));

        final CheckBox cbStartAsFullscreen = findViewById(R.id.CBStartAsFullscreen);
        String startAsFsExtra = shortcut.getExtra("startAsFullscreen");
        cbStartAsFullscreen.setChecked(!startAsFsExtra.isEmpty() ? startAsFsExtra.equals("true") : shortcut.container.isStartAsFullscreen());

        final Spinner sBox64Preset = findViewById(R.id.SBox64Preset);
        Box64PresetManager.loadSpinner(sBox64Preset, shortcut.getExtra("box64Preset", shortcut.container.getBox64Preset()));

        final Spinner sBox64Version = findViewById(R.id.SBox64Version);
        GeneralComponents.loadSpinner(GeneralComponents.Type.BOX64, sBox64Version, shortcut.getExtra("box64Version", shortcut.container.getBox64Version()), DefaultVersion.BOX64);

        final boolean isArm64EC = shortcut.isArm64EC();
        final Spinner sFEXVersion = findViewById(R.id.SFEXVersion);
        final Spinner sFEXPreset = findViewById(R.id.SFEXPreset);
        final Spinner sFEXPresetCustom = findViewById(R.id.SFEXPresetCustom);
        findViewById(R.id.FLBox64).setVisibility(isArm64EC ? View.GONE : View.VISIBLE);
        findViewById(R.id.FLFEX).setVisibility(isArm64EC ? View.VISIBLE : View.GONE);
        if (isArm64EC) {
            ContentsManager contentsManager = new ContentsManager(context);
            contentsManager.syncContents();
            ContainerDetailFragment.updateFEXVersionSpinner(context, contentsManager, sFEXVersion);
            AppUtils.setSpinnerSelectionFromValue(sFEXVersion, shortcut.getExtra("fexVersion", shortcut.container.getFexVersion()));
            FEXPresetManager.loadSpinner(sFEXPresetCustom, shortcut.getExtra("fexPresetCustom", shortcut.container.getFexPresetCustom()));
            sFEXPreset.setSelection(Integer.parseInt(shortcut.getExtra("fexPreset", String.valueOf(shortcut.container.getFexPreset()))));
        }

        final Spinner sControlsProfile = findViewById(R.id.SControlsProfile);
        loadControlsProfileSpinner(sControlsProfile, shortcut.getExtra("controlsProfile", "0"));

        final Spinner sDInputMapperType = findViewById(R.id.SDInputMapperType);
        sDInputMapperType.setSelection(Byte.parseByte(shortcut.getExtra("dinputMapperType", String.valueOf(GamepadHandler.DINPUT_MAPPER_TYPE_XINPUT))));

        final Spinner sPreferredInputApi = findViewById(R.id.SPreferredInputApi);
        sPreferredInputApi.setSelection(Byte.parseByte(shortcut.getExtra("preferredInputApi", String.valueOf(GamepadHandler.PreferredInputApi.AUTO.ordinal()))));

        final Spinner sWinVersion = findViewById(R.id.SWinVersion);
        WinVersions.loadSpinner(sWinVersion, shortcut.getExtra("winVersion", shortcut.container.getWinVersion()));

        ContainerDetailFragment.createWinComponentsTab(getContentView(), shortcut.getExtra("wincomponents", shortcut.container.getWinComponents()));
        final EnvVarsView envVarsView = createEnvVarsTab();

        AppUtils.setupTabLayout(getContentView(), R.id.TabLayout, R.id.LLTabWinComponents, R.id.LLTabEnvVars, R.id.LLTabAdvanced);

        findViewById(R.id.BTExtraArgsMenu).setOnClickListener((v) -> {
            PopupMenu popupMenu = new PopupMenu(context, v);
            popupMenu.inflate(R.menu.extra_args_popup_menu);
            popupMenu.setOnMenuItemClickListener((menuItem) -> {
                String value = String.valueOf(menuItem.getTitle());
                String execArgs = etExecArgs.getText().toString();
                if (!execArgs.contains(value)) etExecArgs.setText(!execArgs.isEmpty() ? execArgs+" "+value : value);
                return true;
            });
            popupMenu.show();
        });

        setOnConfirmCallback(() -> {
            String name = etName.getText().toString().trim();
            if (!shortcut.name.equals(name) && !name.isEmpty()) {
                renameShortcut(name);
            }
            else {
                String graphicsDriver = graphicsDriverPicker.getGraphicsDriver();
                String dxwrapper = dxwrapperPicker.getDXWrapper();
                String dxwrapperConfig = dxwrapperPicker.getDXWrapperConfig();
                String graphicsDriverConfig = graphicsDriverPicker.getGraphicsDriverConfig();
                String audioDriverConfig = vAudioDriverConfig.getTag().toString();
                String audioDriver = StringUtils.parseIdentifier(sAudioDriver.getSelectedItem());
                String screenSize = ContainerDetailFragment.getScreenSize(getContentView());

                String execArgs = etExecArgs.getText().toString();
                /* the shortcut keeps its own copy of every setting (see Shortcut.takeContainerSnapshot),
                 * so store each value even when it matches the container; only Auto screen size follows it */
                shortcut.putExtra("execArgs", !execArgs.isEmpty() ? execArgs : null);
                shortcut.putExtra("screenSize", sScreenSize.getSelectedItemPosition() != SCREEN_SIZE_AUTO_POSITION ? screenSize : null);
                String screenOrientation = ContainerDetailFragment.getScreenOrientation(getContentView());
                shortcut.putExtra("screenOrientation", screenOrientation);
                shortcut.putExtra("swapResolution", String.valueOf(cbSwapResolution.isChecked()));
                shortcut.putExtra("graphicsDriver", graphicsDriver);
                shortcut.putExtra("dxwrapper", dxwrapper);
                shortcut.putExtra("dxwrapperConfig", dxwrapperConfig);
                shortcut.putExtra("graphicsDriverConfig", graphicsDriverConfig);

                if (sOpenGLRender != null) {
                    String useEGL = sOpenGLRender.getSelectedItemPosition() == 1 ? "y" : "n";
                    shortcut.putExtra("useEGL", useEGL);
                }

                shortcut.putExtra("audioDriver", audioDriver);
                shortcut.putExtra("audioDriverConfig", audioDriverConfig);
                shortcut.putExtra("forceFullscreen", cbForceFullscreen.isChecked() ? "1" : null);
                shortcut.putExtra("stretchToScreen", cbStretchToScreen.isChecked() ? "1" : null);
                shortcut.putExtra("startAsFullscreen", String.valueOf(cbStartAsFullscreen.isChecked()));

                String wincomponents = ContainerDetailFragment.getWinComponents(getContentView());
                shortcut.putExtra("wincomponents", wincomponents);

                String envVars = envVarsView.getEnvVars();
                shortcut.putExtra("envVars", !envVars.isEmpty() ? envVars : null);

                String box64Preset = Box64PresetManager.getSpinnerSelectedId(sBox64Preset);
                shortcut.putExtra("box64Preset", box64Preset);

                String box64Version = StringUtils.parseIdentifier(sBox64Version.getSelectedItem());
                shortcut.putExtra("box64Version", box64Version);

                if (isArm64EC) {
                    shortcut.putExtra("fexVersion", sFEXVersion.getSelectedItem().toString());
                    shortcut.putExtra("fexPreset", String.valueOf(sFEXPreset.getSelectedItemPosition()));
                    shortcut.putExtra("fexPresetCustom", FEXPresetManager.getSpinnerSelectedId(sFEXPresetCustom));
                }

                ArrayList<ControlsProfile> profiles = inputControlsManager.getProfiles(true);
                int controlsProfile = sControlsProfile.getSelectedItemPosition() > 0 ? profiles.get(sControlsProfile.getSelectedItemPosition()-1).id : 0;
                shortcut.putExtra("controlsProfile", String.valueOf(controlsProfile));

                int dinputMapperType = sDInputMapperType.getSelectedItemPosition();
                shortcut.putExtra("dinputMapperType", dinputMapperType != GamepadHandler.DINPUT_MAPPER_TYPE_XINPUT ? String.valueOf(dinputMapperType) : null);

                int preferredInputApi = sPreferredInputApi.getSelectedItemPosition();
                shortcut.putExtra("preferredInputApi", preferredInputApi != GamepadHandler.PreferredInputApi.AUTO.ordinal() ? String.valueOf(preferredInputApi): null);

                String winVersion = ((WinVersions.WinVersion)sWinVersion.getSelectedItem()).version;
                shortcut.putExtra("winVersion", winVersion);

                boolean targetChanged = false;
                if (!targetExeChoices.isEmpty()) {
                    int selectedExeIdx = sTargetExe.getSelectedItemPosition();
                    if (selectedExeIdx >= 0 && selectedExeIdx < targetExeChoices.size() && selectedExeIdx != originalExeIndex) {
                        File chosenExe = targetExeChoices.get(selectedExeIdx);
                        String newDosPath = WineUtils.unixToDOSPath(chosenExe.getAbsolutePath(), shortcut.container);
                        if (newDosPath != null && newDosPath.contains(":")) {
                            shortcut.updateTargetPath(newDosPath);
                            targetChanged = true;
                        }
                    }
                }
                if (!targetChanged) shortcut.saveData();
                else fragment.refreshContent();

                boolean requireRestart = graphicsDriver.equals(GraphicsDrivers.VORTEK) && VortekConfigDialog.isRequireRestart(oldGraphicsDriverConfig, graphicsDriverConfig);
                if (requireRestart) ContentDialog.confirm(context, R.string.the_settings_have_been_changed_do_you_want_to_restart_the_app, () -> AppUtils.restartApplication(context));
            }
        });
    }

    private void renameShortcut(String newName) {
        newName = StringUtils.clearReservedChars(newName);
        File parent = shortcut.file.getParentFile();
        File newFile = new File(parent, newName+".desktop");
        if (!newFile.isFile()) shortcut.file.renameTo(newFile);

        File linkFile = new File(parent, shortcut.name+".lnk");
        if (linkFile.isFile()) {
            newFile = new File(parent, newName+".lnk");
            if (!newFile.isFile()) linkFile.renameTo(newFile);
        }
        fragment.refreshContent();
    }

    private EnvVarsView createEnvVarsTab() {
        final View view = getContentView();
        final Context context = view.getContext();
        final EnvVarsView envVarsView = view.findViewById(R.id.EnvVarsView);
        envVarsView.setEnvVars(new EnvVars(shortcut.getExtra("envVars")));
        view.findViewById(R.id.BTAddEnvVar).setOnClickListener((v) -> (new AddEnvVarDialog(context, envVarsView)).show());
        return envVarsView;
    }

    private void loadControlsProfileSpinner(Spinner spinner, String selectedValue) {
        final Context context = fragment.getContext();
        final ArrayList<ControlsProfile> profiles = inputControlsManager.getProfiles(true);
        ArrayList<String> values = new ArrayList<>();
        values.add(context.getString(R.string.none));

        int selectedPosition = 0;
        int selectedId = Integer.parseInt(selectedValue);
        for (int i = 0; i < profiles.size(); i++) {
            ControlsProfile profile = profiles.get(i);
            if (profile.id == selectedId) selectedPosition = i + 1;
            values.add(profile.getName());
        }

        spinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, values));
        spinner.setSelection(selectedPosition, false);
    }
}
