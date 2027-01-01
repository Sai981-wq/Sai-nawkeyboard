package com.sainaw.mm.board;

import java.util.HashMap;
import java.util.Map;

public final class ShanThaiConverter {
    private static final String SHAN_CONS = "ၵၶငၸသၺတထၼပၽၾမယရလဝႁဢၷၻၿၹႀ";
    private static final String THAI_CONS = "กขงจสญตถนปผฝมยรลวหอคดบซฆ";
    private static final String SHAN_FINAL = "ၵငၺတၼပမဝသၸလရယၶထၽႁၾ";
    private static final String FINAL_Y = "ႆ";
    private static final char SEP = 'ฯ';
    private static final String PRE_CHARS = "เแโใไ";
    private static final String MID_CHARS = "ิีืุูั็";
    private static final String POST_CHARS = "ะาอ";
    private static final String BLOCK_CHARS = "ิีืุูั็่้๊๋ะา";

    private static final Map<Character, String> RC = new HashMap<>();
    private static final Map<Character, String> RM = new HashMap<>();
    private static final Map<Character, String> RT = new HashMap<>();
    private static final Map<Character, String> RF = new HashMap<>();
    private static final Map<String, String> RV = new HashMap<>();
    private static final Map<Character, String> EXTRA = new HashMap<>();

    private static final class Parsed {
        final String text;
        final int end;

        Parsed(String text, int end) {
            this.text = text;
            this.end = end;
        }
    }

    static {
        Map<Character, Character> consMap = new HashMap<>();
        for (int i = 0; i < SHAN_CONS.length(); i++) {
            char sc = SHAN_CONS.charAt(i);
            char tc = THAI_CONS.charAt(i);
            consMap.put(sc, tc);
            RC.put(tc, String.valueOf(sc));
        }
        for (int i = 0; i < SHAN_FINAL.length(); i++) {
            char sc = SHAN_FINAL.charAt(i);
            Character tc = consMap.get(sc);
            if (tc != null) {
                RF.put(tc, String.valueOf(sc));
            }
        }

        RM.put('ว', "ႂ");
        RM.put('ย', "ျ");
        RM.put('ร', "ြ");

        RT.put('่', "ႇ");
        RT.put('้', "ႈ");
        RT.put('๊', "ႉ");
        RT.put('๋', "း");

        addVowel("", "", "", "ะ");
        addVowel("F", "", "ั", "");
        addVowel("ႃ", "", "", "า");
        addVowel("ၢF", "", "", "า");
        addVowel("ိ", "", "ิ", "ะ");
        addVowel("ိF", "", "ิ", "");
        addVowel("ီ", "", "ี", "");
        addVowel("ီF", "", "ี", "");
        addVowel("ု", "", "ุ", "ะ");
        addVowel("ုF", "", "ุ", "");
        addVowel("ူ", "", "ู", "");
        addVowel("ူF", "โ", "", "");
        addVowel("ူဝ်", "โ", "", "ะ");
        addVowel("ေ", "เ", "", "");
        addVowel("ဵF", "เ", "็", "");
        addVowel("ႄ", "แ", "", "");
        addVowel("ႅF", "แ", "", "");
        addVowel("ေႃ", "", "", "อ");
        addVowel("ွF", "", "", "อ");
        addVowel("ို", "", "ื", "ะ");
        addVowel("ိုF", "", "ื", "");
        addVowel("ိူ", "เ", "ื", "ะ");
        addVowel("ိူF", "เ", "ื", "อ");
        addVowel("ိူဝ်", "เ", "ื", "");
        addVowel("ႂ်", "ใ", "", "");
        addVowel("ႆ", "ไ", "", "");
        addVowel("ဝ်", "เ", "", "า");

        String extraSrc = "ศษณฎฑฏฐฒธทภพฟฬชฉฮฃฅ";
        String extraDst = "สสนดดตถถถถผผฝลจสหขค";
        for (int i = 0; i < extraSrc.length(); i++) {
            EXTRA.put(extraSrc.charAt(i), String.valueOf(extraDst.charAt(i)));
        }
        EXTRA.put('ำ', "ัม");
    }

    private ShanThaiConverter() {}

    private static void addVowel(String shan, String pre, String mid, String post) {
        boolean hasFin = shan.endsWith("F");
        String key = pre + "\0" + mid + "\0" + post + "\0" + (hasFin ? "1" : "0");
        if (!RV.containsKey(key)) {
            RV.put(key, shan);
        }
    }

    private static String decode(String pre, char c, String med, String mid, String tone, String post, String fin) {
        boolean hasFin = !fin.isEmpty();
        String key = pre + "\0" + mid + "\0" + post + "\0" + (hasFin ? "1" : "0");
        String v = RV.get(key);
        if (v == null) {
            return null;
        }
        String vv = v.endsWith("F") ? v.substring(0, v.length() - 1) : v;
        String f = "";
        if (hasFin) {
            f = "ย".equals(fin) ? FINAL_Y : RF.get(fin.charAt(0)) + "်";
        }
        String shanC = RC.get(c);
        if (shanC == null) {
            return null;
        }
        String shanMed = med.isEmpty() ? "" : RM.get(med.charAt(0));
        String shanTone = tone.isEmpty() ? "" : RT.get(tone.charAt(0));
        return shanC + (shanMed != null ? shanMed : "") + vv + f + (shanTone != null ? shanTone : "");
    }

    private static Parsed parseOne(String s, int i) {
        int len = s.length();
        if (i >= len) {
            return null;
        }
        String pre = "";
        int ci = i;
        if (PRE_CHARS.indexOf(s.charAt(i)) >= 0) {
            pre = String.valueOf(s.charAt(i));
            ci = i + 1;
        }
        if (ci >= len || !RC.containsKey(s.charAt(ci))) {
            return null;
        }
        char c = s.charAt(ci);
        int j0 = ci + 1;
        Parsed best = null;

        String[] meds;
        if (j0 < len && RM.containsKey(s.charAt(j0))) {
            meds = new String[]{"", String.valueOf(s.charAt(j0))};
        } else {
            meds = new String[]{""};
        }

        for (String med : meds) {
            int j = j0 + med.length();
            int k = j;
            while (k < len && MID_CHARS.indexOf(s.charAt(k)) >= 0) {
                k++;
            }
            String mid = s.substring(j, k);
            String tone = "";
            if (k < len && RT.containsKey(s.charAt(k))) {
                tone = String.valueOf(s.charAt(k));
                k++;
            }

            String[] posts;
            if (k < len && POST_CHARS.indexOf(s.charAt(k)) >= 0) {
                posts = new String[]{String.valueOf(s.charAt(k)), ""};
            } else {
                posts = new String[]{""};
            }

            for (String post : posts) {
                int q = k + post.length();
                String[] fins;
                if (q < len && RF.containsKey(s.charAt(q))) {
                    fins = new String[]{String.valueOf(s.charAt(q)), ""};
                } else {
                    fins = new String[]{""};
                }
                for (String fin : fins) {
                    int e = q + fin.length();
                    if (e < len && BLOCK_CHARS.indexOf(s.charAt(e)) >= 0) {
                        continue;
                    }
                    String r = decode(pre, c, med, mid, tone, post, fin);
                    if (r != null && (best == null || e > best.end)) {
                        best = new Parsed(r, e);
                    }
                }
            }
        }
        return best;
    }

    public static String thaiToShan(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder translated = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            String rep = EXTRA.get(ch);
            if (rep != null) {
                translated.append(rep);
            } else {
                translated.append(ch);
            }
        }
        String t = translated.toString();
        StringBuilder out = new StringBuilder(t.length());
        int i = 0;
        int len = t.length();
        while (i < len) {
            Parsed p = parseOne(t, i);
            if (p != null) {
                i = p.end;
                if (i < len && t.charAt(i) == SEP) {
                    i++;
                }
                out.append(p.text);
                continue;
            }
            char ch = t.charAt(i++);
            if (ch < '\u0e00' || ch > '\u0e7f') {
                out.append(ch);
            }
        }
        return out.toString();
    }
}
