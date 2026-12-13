package com.winlator.contentdialog;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.text.Html;
import android.text.method.LinkMovementMethod;
import android.view.View;
import android.widget.TextView;

import com.winlator.BuildConfig;
import com.winlator.R;
import com.winlator.core.FileUtils;
import com.winlator.core.WineInfo;
import com.winlator.xenvironment.RootFS;
import com.winlator.xenvironment.RootFSInstaller;

import java.io.File;

public class AboutDialog extends ContentDialog {
    public AboutDialog(Context context) {
        super(context, R.layout.about_dialog);
        findViewById(R.id.LLBottomBar).setVisibility(View.GONE);

        try {
            final PackageInfo pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);

            TextView tvWebpage = findViewById(R.id.TVWebpage);
            tvWebpage.setText(Html.fromHtml("<a href=\"https://github.com/aresgod70/WinLutus\">AresGod70/WinLutus</a>", Html.FROM_HTML_MODE_LEGACY));
            tvWebpage.setMovementMethod(LinkMovementMethod.getInstance());

            TextView tvModifiedBy = findViewById(R.id.TVModifiedBy);
            tvModifiedBy.setText(Html.fromHtml("AresGod70 (<a href=\"https://github.com/aresgod70\">github.com/aresgod70</a>)", Html.FROM_HTML_MODE_LEGACY));
            tvModifiedBy.setMovementMethod(LinkMovementMethod.getInstance());

            ((TextView)findViewById(R.id.TVAppVersion)).setText(context.getString(R.string.version)+" "+pInfo.versionName+
                "\nBuild "+BuildConfig.GIT_COMMIT+" ("+BuildConfig.BUILD_DATE+")\n"+getWineBuild(context));

            String creditsAndThirdPartyAppsHTML = String.join("<br />",
                "Original Winlator (<a href=\"https://github.com/brunodev85/winlator\">brunodev85</a>)",
                "winlator-zmod (<a href=\"https://github.com/moze30/winlator-zmod\">moze30</a>)",
                "Hostei Mod (<a href=\"http://52emu.cn\">52emu.cn</a>)",
                "Wine (<a href=\"https://www.winehq.org\">winehq.org</a>)",
                "Box86/Box64 (<a href=\"https://github.com/ptitSeb\">ptitSeb</a>)",
                "Box64 fix (<a href=\"https://github.com/Pipetto-crypto/box64\">Pipetto-crypto</a>)",
                "FEX (<a href=\"https://github.com/FEX-Emu\">FEX-Emu</a>)",
                "Mesa: Turnip/Zink/VirGL (<a href=\"https://www.mesa3d.org\">mesa3d.org</a>)",
                "Nightly Turnip (<a href=\"https://github.com/The412Banner/Banners-Turnip\">The412Banner</a>)",
                "DXVK (<a href=\"https://github.com/doitsujin/dxvk\">doitsujin</a>)",
                "VKD3D (<a href=\"https://gitlab.winehq.org/wine/vkd3d\">WineHQ</a>)",
                "GPLAsync patch (<a href=\"https://gitlab.com/Ph42oN\">Ph42oN</a>)",
                "Sarek (<a href=\"https://github.com/pythonlover02\">pythonlover02</a>)",
                "Pre Regression (<a href=\"https://github.com/Arihany/WinlatorWCPHub\">Arihany</a>)",
                "GLIBC Patches (<a href=\"https://github.com/termux-pacman/glibc-packages\">Termux Pacman</a>)",
                "CNC DDraw (<a href=\"https://github.com/FunkyFr3sh/cnc-ddraw\">FunkyFr3sh</a>)",
                "mkxp-z (<a href=\"https://github.com/mkxp-z/mkxp-z\">mkxp-z</a>)",
                "KiriKiri2 (<a href=\"https://github.com/2468785842/krkr2\">krkr2</a>)",
                "Ruffle (<a href=\"https://ruffle.rs\">ruffle.rs</a>)",
                "Ren'Py (<a href=\"https://www.renpy.org\">renpy.org</a>)",
                "Godot (<a href=\"https://godotengine.org\">godotengine.org</a>)",
                "Search icon (<a href=\"https://www.flaticon.com/free-icons/search\">Flaticon</a>)"
            );

            TextView tvCreditsAndThirdPartyApps = findViewById(R.id.TVCreditsAndThirdPartyApps);
            tvCreditsAndThirdPartyApps.setText(Html.fromHtml(creditsAndThirdPartyAppsHTML, Html.FROM_HTML_MODE_LEGACY));
            tvCreditsAndThirdPartyApps.setMovementMethod(LinkMovementMethod.getInstance());
        }
        catch (PackageManager.NameNotFoundException e) {}
    }

    /* the built-in Wine: its version, the package version installed in the rootfs and,
     * when the package has one, the Wine build it was made from */
    private static String getWineBuild(Context context) {
        RootFS rootFS = RootFS.find(context);
        String text = "Wine "+WineInfo.MAIN_WINE_VERSION.version+" (package "+rootFS.getWineVersion()+"/"+RootFSInstaller.WINE_VERSION+")";
        File buildFile = new File(rootFS.getRootDir(), WineInfo.MAIN_WINE_VERSION.path+"/.build");
        if (buildFile.isFile()) {
            String build = FileUtils.readString(buildFile);
            if (build != null && !build.trim().isEmpty()) text += "\n"+build.trim();
        }
        return text;
    }
}
