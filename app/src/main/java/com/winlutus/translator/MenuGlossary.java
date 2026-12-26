package com.winlutus.translator;

import java.util.HashMap;
import java.util.Map;

/**
 * Fixed English for common Japanese game menu / UI words. Translation models turn a lone menu word into a
 * sentence ("アダルト設定" -> "I'm an adult.", "かんたん" -> "It's easy."); a whole OCR block that is one of
 * these words gets the fixed text instead and skips the translator.
 */
final class MenuGlossary {
    private MenuGlossary() {}

    private static final String[] ENTRIES = {
        // Title screen
        "はじめから", "New Game", "最初から", "New Game", "ニューゲーム", "New Game",
        "つづきから", "Continue", "続きから", "Continue", "コンティニュー", "Continue",
        "前回のつづきから", "Continue from Last Time", "前回の続きから", "Continue from Last Time",
        "ゲーム終了", "Quit Game", "終了", "Quit", "ゲームをやめる", "Quit Game", "やめる", "Cancel",
        "タイトル", "Title", "タイトルへ", "To Title", "タイトルに戻る", "Return to Title", "タイトルへ戻る", "Return to Title",
        "おまけ", "Extras", "オマケ", "Extras", "エクストラ", "Extras", "ギャラリー", "Gallery",
        "回想", "Recollection", "回想モード", "Recollection Mode", "回想部屋", "Recollection Room", "シーン回想", "Scene Recollection",
        "CGモード", "CG Mode", "CG鑑賞", "CG Gallery", "音楽鑑賞", "Music Room", "サウンドモード", "Sound Mode",
        "クレジット", "Credits", "スタッフ", "Staff", "スタッフロール", "Staff Roll", "マニュアル", "Manual", "ヘルプ", "Help",
        "ゲーム開始", "Start Game", "ゲームスタート", "Start Game", "スタート", "Start",
        "初期化", "Reset", "オプション", "Options", "設定", "Settings", "コンフィグ", "Config", "環境設定", "Settings",
        // Save / load
        "セーブ", "Save", "ロード", "Load", "セーブする", "Save", "ロードする", "Load", "保存", "Save", "読み込み", "Load", "読込", "Load",
        "クイックセーブ", "Quick Save", "クイックロード", "Quick Load", "Qセーブ", "Q.Save", "Qロード", "Q.Load",
        "オートセーブ", "Autosave", "セーブデータ", "Save Data", "データ", "Data", "ファイル", "File",
        "空き", "Empty", "空きスロット", "Empty Slot", "データなし", "No Data", "ノーデータ", "No Data",
        "上書き", "Overwrite", "上書きしますか？", "Overwrite?", "削除", "Delete", "コピー", "Copy",
        "セーブしますか？", "Save?", "ロードしますか？", "Load?",
        // Choices / buttons
        "はい", "Yes", "いいえ", "No", "キャンセル", "Cancel", "決定", "Confirm", "確認", "Confirm",
        "戻る", "Back", "閉じる", "Close", "次へ", "Next", "前へ", "Previous", "次", "Next", "前", "Previous",
        "本当によろしいですか？", "Are you sure?", "よろしいですか？", "Is that OK?",
        "終了しますか？", "Quit?", "ゲームを終了しますか？", "Quit the game?", "タイトルに戻りますか？", "Return to the title?",
        // Settings
        "音量", "Volume", "音量設定", "Volume Settings", "全体音量", "Master Volume", "マスター音量", "Master Volume",
        "BGM音量", "BGM Volume", "BGS音量", "BGS Volume", "ME音量", "ME Volume", "SE音量", "SE Volume",
        "ボイス", "Voice", "ボイス音量", "Voice Volume", "音声", "Voice", "効果音", "Sound Effects", "効果音量", "SE Volume",
        "文字速度", "Text Speed", "テキスト速度", "Text Speed", "メッセージ速度", "Message Speed", "表示速度", "Display Speed",
        "オート", "Auto", "オートモード", "Auto Mode", "オート速度", "Auto Speed",
        "オートメッセージ", "Auto Message", "オートメッセージ待機時間", "Auto Message Wait Time",
        "スキップ", "Skip", "既読スキップ", "Skip Read Text", "未読スキップ", "Skip Unread Text", "メッセージスキップ", "Message Skip",
        "全画面", "Fullscreen", "フルスクリーン", "Fullscreen", "ウィンドウ", "Window", "ウィンドウモード", "Windowed Mode",
        "画面設定", "Screen Settings", "画面モード", "Screen Mode", "解像度", "Resolution",
        "常時ダッシュ", "Always Dash", "コマンド記憶", "Command Memory",
        "キー設定", "Key Settings", "キーコンフィグ", "Key Config", "パッド設定", "Gamepad Settings", "ゲームパッド", "Gamepad",
        "戦闘設定", "Battle Settings", "システム設定", "System Settings", "アダルト設定", "Adult Settings",
        "初期設定", "Initial Settings", "周回設定", "New Game+ Settings", "周回", "New Game+", "強くてニューゲーム", "New Game+",
        "難易度", "Difficulty", "かんたん", "Easy", "簡単", "Easy", "やさしい", "Easy", "イージー", "Easy",
        "ふつう", "Normal", "普通", "Normal", "ノーマル", "Normal",
        "むずかしい", "Hard", "難しい", "Hard", "ハード", "Hard",
        "有り", "On", "無し", "Off", "あり", "On", "なし", "Off", "オン", "On", "オフ", "Off",
        "有効", "Enabled", "無効", "Disabled", "表示", "Show", "非表示", "Hide",
        "大", "Large", "中", "Medium", "小", "Small", "高", "High", "低", "Low", "長", "Long", "短", "Short",
        "速い", "Fast", "遅い", "Slow", "デフォルト", "Default", "初期値", "Default", "初期値に戻す", "Restore Defaults",
        // Battle
        "たたかう", "Fight", "戦う", "Fight", "攻撃", "Attack", "こうげき", "Attack", "防御", "Guard", "ぼうぎょ", "Guard",
        "スキル", "Skills", "魔法", "Magic", "まほう", "Magic", "特技", "Skills", "逃げる", "Escape", "にげる", "Escape",
        "オートバトル", "Auto Battle", "作戦", "Tactics",
        // Main menu / status
        "メニュー", "Menu", "メニューム", "Menu", "ステータス", "Status", "アイテム", "Items", "どうぐ", "Items", "道具", "Items",
        "装備", "Equip", "そうび", "Equip", "並び替え", "Formation", "並べ替え", "Formation", "隊列", "Formation",
        "大事なもの", "Key Items", "だいじなもの", "Key Items", "武器", "Weapons", "防具", "Armor",
        "盾", "Shield", "頭", "Head", "体", "Body", "装飾品", "Accessory", "アクセサリー", "Accessory",
        "最強装備", "Optimize", "全て外す", "Remove All", "外す", "Remove", "所持金", "Gold", "お金", "Money", "所持数", "Owned",
        "レベル", "Level", "経験値", "EXP", "次のレベルまで", "To Next Level", "最大HP", "Max HP", "最大MP", "Max MP",
        "攻撃力", "Attack", "防御力", "Defense", "魔法力", "M.Attack", "魔力", "Magic", "魔法防御", "M.Defense",
        "敏捷性", "Agility", "素早さ", "Speed", "すばやさ", "Speed", "運", "Luck",
        "命中率", "Hit Rate", "回避率", "Evasion", "会心率", "Critical Rate", "状態", "State", "職業", "Class",
        "システム", "System", "ジュエル", "Jewels", "魔法石", "Magic Stones",
        // Shop
        "買う", "Buy", "売る", "Sell", "購入", "Buy", "売却", "Sell", "ショップ", "Shop", "お店", "Shop",
        // Visual novel controls
        "ログ", "Log", "バックログ", "Backlog", "履歴", "History", "早送り", "Fast Forward",
        "画面", "Screen", "再生", "Play", "停止", "Stop",
        // More settings and system words
        "全般", "General", "全般設定", "General Settings", "詳細", "Details", "詳細設定", "Advanced Settings",
        "その他", "Other", "文章表示", "Text Display", "フォント", "Font",
        "文字スピード", "Text Speed", "テキストスピード", "Text Speed", "メッセージスピード", "Message Speed",
        "メッセージウィンドウ", "Message Window", "不透明度", "Opacity", "透明度", "Transparency",
        "メッセージウィンドウ不透明度", "Message Window Opacity", "ウインドウ", "Window", "ウインドウモード", "Windowed Mode",
        "未読文章も早送りする", "Fast-Forward Unread Text",
        "セーブ/ロード", "Save/Load", "ロード/セーブ", "Load/Save", "セーブスロット", "Save Slot", "スロット", "Slot",
        "タイトル画面", "Title Screen", "タイトル画面に戻る", "Return to Title", "タイトル画面へ戻る", "Return to Title",
        "ゲームを終了する", "Quit Game", "ゲームを終了", "Quit Game",
        "引継", "Carry Over", "引継ぎ", "Carry Over", "引き継ぎ", "Carry Over", "初期", "Reset",
        "セリフ", "Dialogue", "セリフver", "Dialogue Ver.", "マイルド", "Mild", "陰毛", "Pubic Hair",
        "ループ音", "Loop Sound", "Hループ音", "H Loop Sound",
        "精神力", "Spirit", "精神", "Spirit", "シャットダウン", "Shut Down",
        // Status screens and outfits
        "身体", "Body", "主人公", "Protagonist", "名前", "Name", "日数", "Days", "経過日数", "Days Passed",
        "体力", "Stamina", "好感度", "Affection", "感度", "Sensitivity", "淫乱度", "Lewdness", "露出度", "Exposure",
        "性欲", "Lust", "承認欲求", "Need for Approval", "フォロワー", "Followers",
        "プレイ時間", "Play Time", "現在地", "Location", "場所", "Location", "時間", "Time",
        "裸", "Naked", "全裸", "Naked", "私服", "Casual Clothes", "制服", "Uniform", "学生服", "School Uniform",
        "水着", "Swimsuit", "下着", "Underwear", "服装", "Outfit", "着替え", "Change Clothes", "衣装", "Costume",
    };

    private static final Map<String, String> MAP = new HashMap<>();
    static {
        for (int i = 0; i + 1 < ENTRIES.length; i += 2) MAP.put(sameKana(ENTRIES[i]), ENTRIES[i + 1]);
    }

    private static final String EDGE_MARKS = "\u25b6\u25ba\u30fb\u25cf\u25cb\u25c6\u25c7\u25a0\u25a1\u2605\u2606\u300a\u300b\u3010\u3011\uff3b\uff3d[]\u3008\u3009<>\uff1c\uff1e";

    /** Fixed English for a whole menu item, or null. Japanese to English only. */
    static String lookup(String text, String sourceLang, String targetLang) {
        if (text == null || !"ja".equalsIgnoreCase(sourceLang) || targetLang == null
                || !targetLang.toLowerCase(java.util.Locale.ENGLISH).startsWith("en")) {
            return null;
        }
        String s = normalize(text);
        if (s.isEmpty() || s.length() > 24) return null;
        String word = word(s);
        if (word != null) return word;
        // "<menu word>：<number>" (status lines such as 所持金：10000)
        java.util.regex.Matcher m = LABEL_VALUE.matcher(s);
        if (m.matches()) {
            String label = word(m.group(1));
            if (label != null) return label + ": " + m.group(2);
        }
        return null;
    }

    private static final java.util.regex.Pattern LABEL_VALUE = java.util.regex.Pattern.compile(
            "(.+?)[\uff1a:]([0-9\uff10-\uff19][0-9\uff10-\uff19,\uff0c./\uff0f%\uff05+:\uff1a\\-]*)");

    private static String word(String s) {
        if (s.length() > 16) return null;
        String hit = MAP.get(s);
        if (hit != null) return hit;
        // "<menu word>(の)設定" / "<menu word>音量" / "<menu word>モード"
        String[][] suffixes = {{"の設定", " Settings"}, {"設定", " Settings"}, {"音量", " Volume"}, {"モード", " Mode"}};
        for (String[] suf : suffixes) {
            if (s.length() > suf[0].length() && s.endsWith(suf[0])) {
                String head = MAP.get(s.substring(0, s.length() - suf[0].length()));
                if (head != null && !head.endsWith(suf[1].trim())) return head + suf[1];
            }
        }
        return null;
    }

    /** Trims cursor marks, decorative brackets and a trailing colon around a menu item. */
    static String normalize(String text) {
        String s = text.trim().replace('\u3000', ' ').trim();
        int a = 0, b = s.length();
        while (a < b && (EDGE_MARKS.indexOf(s.charAt(a)) >= 0 || Character.isWhitespace(s.charAt(a)))) a++;
        while (b > a && (EDGE_MARKS.indexOf(s.charAt(b - 1)) >= 0 || Character.isWhitespace(s.charAt(b - 1))
                || s.charAt(b - 1) == '\uff1a' || s.charAt(b - 1) == ':' || s.charAt(b - 1) == '\u3002')) b--;
        s = s.substring(a, b);
        // OCR reads ？ as ? and drops spaces; keep lookups stable.
        return sameKana(s).replace('?', '\uff1f').replace('!', '\uff01').replace('\uff0f', '/').replace(" ", "");
    }

    /**
     * Katakana ヘ/ベ/ペ look the same as hiragana へ/べ/ぺ; OCR mixes them up. Small ァィゥェォ are folded to
     * full size too: games spell クィック/クイック and ウィンドウ/ウインドウ both ways, and OCR misreads the size.
     */
    private static String sameKana(String s) {
        s = s.replace('\u30d8', '\u3078').replace('\u30d9', '\u3079').replace('\u30da', '\u307a');
        StringBuilder b = new StringBuilder(s);
        for (int i = 0; i < b.length(); i++) {
            char c = b.charAt(i);
            if (c == '\u30a1' || c == '\u30a3' || c == '\u30a5' || c == '\u30a7' || c == '\u30a9') b.setCharAt(i, (char) (c + 1));
        }
        return b.toString();
    }
}
