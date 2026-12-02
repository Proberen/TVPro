package com.fongmi.android.tv.guanying;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Work identity is separate from the original provider/site/vod id used by the player. */
final class WorkMatcher {
    enum Match { EXACT, UNCERTAIN, DIFFERENT }

    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])");
    private static final Pattern EDITION = Pattern.compile("(?i)[（(\\[【]\\s*(?:19\\d{2}|20\\d{2}|4k|蓝光|高清|1080p|2160p|国语(?:版)?|普通话(?:版)?|粤语(?:版)?|中字)\\s*[）)\\]】]");
    private static final Pattern SEASON = Pattern.compile("(?i)(?:第\\s*([零〇一二两三四五六七八九十百\\d]+)\\s*[季部]|\\bseason\\s*(\\d+)\\b|(?<![a-z])s(\\d+)(?![a-z\\d]))");
    private static final Pattern NOISE = Pattern.compile("(?i)电台|電台|广播|廣播|(?<![a-z])(?:fm|mv)(?![a-z])|音乐|音樂|听书|有声|相声|评书|戏曲|小品|儿歌|体育直播|资讯|新闻|小说|漫画");
    private static final Pattern SHORT = Pattern.compile("短剧|短劇|爽剧|竖屏|微短");
    private static final Pattern PUNCT = Pattern.compile("[\\p{P}\\p{Z}\\s·]+");
    private static final Pattern SPECIAL = Pattern.compile("(?i)解说|解說|速看|预告|預告|先导|花絮|幕后|彩蛋|剪辑|饭制|reaction");

    record Work(String name, String kind, int season, int year) {
        String key() {
            return name + "|" + kind + "|" + season + "|" + year;
        }
    }

    static Work work(String title, String group, String metadata) {
        String text = Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).trim();
        Matcher marker = SEASON.matcher(text);
        int season = 0;
        if (marker.find()) {
            String token = marker.group(1) != null ? marker.group(1) : marker.group(2) != null ? marker.group(2) : marker.group(3);
            season = number(token);
            text = marker.replaceAll("");
        }
        Matcher year = YEAR.matcher(metadata);
        int released = year.find() ? Integer.parseInt(year.group()) : 0;
        if (released == 0) {
            Matcher bracket = EDITION.matcher(text);
            while (bracket.find()) {
                year = YEAR.matcher(bracket.group());
                if (year.find()) { released = Integer.parseInt(year.group()); break; }
            }
        }
        String kind = switch (group) {
            case "movie", "drama", "anime", "variety", "short" -> group;
            default -> kind(group + " " + metadata);
        };
        return new Work(PUNCT.matcher(EDITION.matcher(text).replaceAll("")).replaceAll(""), kind, season, released);
    }

    static Match match(Work target, Work hit) {
        if (target.name.isEmpty() || hit.name.isEmpty()) return Match.DIFFERENT;
        if (!target.kind.isEmpty() && !hit.kind.isEmpty() && !target.kind.equals(hit.kind)) return Match.DIFFERENT;
        if (target.year != 0 && hit.year != 0 && Math.abs(target.year - hit.year) > 1) return Match.DIFFERENT;
        if (!target.name.equals(hit.name)) {
            if (SPECIAL.matcher(hit.name).find() || !hit.name.startsWith(target.name) || target.name.length() < 2) return Match.DIFFERENT;
            return Match.UNCERTAIN;
        }
        if (target.season != hit.season) return target.season == 0 || hit.season == 0 ? Match.UNCERTAIN : Match.DIFFERENT;
        return Match.EXACT;
    }

    static boolean eligible(String key, String name, String kind) {
        String site = key + " " + name;
        return !key.equals("push_agent") && !key.equals("Wexconfig") && !NOISE.matcher(site).find()
                && ("short".equals(kind) || !SHORT.matcher(site).find());
    }

    private static String kind(String value) {
        if (SHORT.matcher(value).find()) return "short";
        if (value.contains("anime") || value.matches(".*(?:动漫|動漫|动画|動畫).*")) return "anime";
        if (value.contains("variety") || value.matches(".*(?:综艺|綜藝|真人秀).*")) return "variety";
        if (value.contains("movie") || value.matches(".*(?:电影|電影|剧场版|劇場版|剧情片|动作片|喜剧片|爱情片|科幻片|恐怖片|纪录片|战争片|惊悚片|犯罪片|悬疑片|动画片).*")) return "movie";
        if (value.contains("drama") || value.matches(".*(?:剧集|劇集|连续剧|連續劇|[產产美日韩台港国國泰欧陸陆][剧劇]|电视剧|電視劇).*")) return "drama";
        return "";
    }

    static int number(String input) {
        if (input.matches("\\d{1,4}")) return Integer.parseInt(input);
        String digits = "零一二三四五六七八九";
        int total = 0, digit = 0;
        for (char c : input.replace('两', '二').replace('〇', '零').toCharArray()) {
            if (c == '十' || c == '百') { total += Math.max(1, digit) * (c == '百' ? 100 : 10); digit = 0; }
            else if (digits.indexOf(c) >= 0) digit = digits.indexOf(c);
            else return -1;
        }
        return total + digit;
    }
}
