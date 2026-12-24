//! 应用解析：把模型给出的应用名称（中文名、英文名、常见简称）映射到 Android 包名，
//! 并为音乐 App 的加密下载格式推断应该交给哪个应用打开。
//! 包名只作为宿主的首选提示，宿主仍会核对应用是否已安装、能否被启动。

/// 常见应用别名表：(包名, 显示名, 别名列表)。别名统一用小写、去空格后比较。
const KNOWN_APPS: &[(&str, &str, &[&str])] = &[
    (
        "com.tencent.qqmusic",
        "QQ音乐",
        &["qq音乐", "qqmusic", "qq music"],
    ),
    (
        "com.netease.cloudmusic",
        "网易云音乐",
        &["网易云音乐", "网易云", "cloudmusic", "neteasemusic"],
    ),
    (
        "com.kugou.android",
        "酷狗音乐",
        &["酷狗音乐", "酷狗", "kugou"],
    ),
    ("cn.kuwo.player", "酷我音乐", &["酷我音乐", "酷我", "kuwo"]),
    ("com.spotify.music", "Spotify", &["spotify"]),
    ("com.tencent.mm", "微信", &["微信", "wechat", "weixin"]),
    ("com.tencent.mobileqq", "QQ", &["qq", "手机qq"]),
    (
        "com.tencent.wework",
        "企业微信",
        &["企业微信", "wework", "wecom"],
    ),
    ("com.alibaba.android.rimet", "钉钉", &["钉钉", "dingtalk"]),
    ("com.ss.android.lark", "飞书", &["飞书", "lark", "feishu"]),
    (
        "com.ss.android.ugc.aweme",
        "抖音",
        &["抖音", "douyin", "tiktok"],
    ),
    ("com.smile.gifmaker", "快手", &["快手", "kuaishou"]),
    (
        "com.xingin.xhs",
        "小红书",
        &["小红书", "xiaohongshu", "rednote"],
    ),
    (
        "tv.danmaku.bili",
        "哔哩哔哩",
        &["哔哩哔哩", "b站", "bilibili", "bili"],
    ),
    ("com.sina.weibo", "微博", &["微博", "weibo"]),
    ("com.zhihu.android", "知乎", &["知乎", "zhihu"]),
    ("com.duowan.kiwi", "虎牙直播", &["虎牙直播", "虎牙", "huya"]),
    ("air.tv.douyu.android", "斗鱼", &["斗鱼", "douyu"]),
    ("com.qiyi.video", "爱奇艺", &["爱奇艺", "iqiyi"]),
    (
        "com.tencent.qqlive",
        "腾讯视频",
        &["腾讯视频", "tencentvideo"],
    ),
    ("com.youku.phone", "优酷", &["优酷", "youku"]),
    ("com.taobao.taobao", "淘宝", &["淘宝", "taobao"]),
    ("com.jingdong.app.mall", "京东", &["京东", "jd", "jingdong"]),
    (
        "com.xunmeng.pinduoduo",
        "拼多多",
        &["拼多多", "pdd", "pinduoduo"],
    ),
    ("com.sankuai.meituan", "美团", &["美团", "meituan"]),
    ("me.ele", "饿了么", &["饿了么", "eleme"]),
    (
        "com.autonavi.minimap",
        "高德地图",
        &["高德地图", "高德", "amap"],
    ),
    ("com.baidu.BaiduMap", "百度地图", &["百度地图", "baidumap"]),
    ("com.baidu.searchbox", "百度", &["百度", "baidu"]),
    ("com.android.chrome", "Chrome", &["chrome", "谷歌浏览器"]),
    (
        "com.google.android.youtube",
        "YouTube",
        &["youtube", "油管"],
    ),
    ("org.telegram.messenger", "Telegram", &["telegram", "电报"]),
    ("com.whatsapp", "WhatsApp", &["whatsapp"]),
];

/// 音乐 App 加密下载格式 -> 来源应用包名。系统播放器无法解码这些格式。
const ENCRYPTED_AUDIO: &[(&str, &str)] = &[
    (".mgg", "com.tencent.qqmusic"),
    (".mgg0", "com.tencent.qqmusic"),
    (".mgg1", "com.tencent.qqmusic"),
    (".mggl", "com.tencent.qqmusic"),
    (".mflac", "com.tencent.qqmusic"),
    (".mflac0", "com.tencent.qqmusic"),
    (".mmp4", "com.tencent.qqmusic"),
    (".qmc0", "com.tencent.qqmusic"),
    (".qmc2", "com.tencent.qqmusic"),
    (".qmc3", "com.tencent.qqmusic"),
    (".qmcflac", "com.tencent.qqmusic"),
    (".qmcogg", "com.tencent.qqmusic"),
    (".tkm", "com.tencent.qqmusic"),
    (".bkcmp3", "com.tencent.qqmusic"),
    (".bkcflac", "com.tencent.qqmusic"),
    (".ncm", "com.netease.cloudmusic"),
    (".uc!", "com.netease.cloudmusic"),
    (".kgm", "com.kugou.android"),
    (".kgma", "com.kugou.android"),
    (".vpr", "com.kugou.android"),
    (".kwm", "cn.kuwo.player"),
];

fn normalize(name: &str) -> String {
    name.chars()
        .filter(|c| !c.is_whitespace() && *c != '·' && *c != '-')
        .flat_map(char::to_lowercase)
        .collect()
}

/// 合法的 Android 包名（至少两段，段内字母数字下划线，首字符为字母）。
pub fn valid_package_name(pkg: &str) -> bool {
    if pkg.is_empty() || pkg.len() > 128 || !pkg.contains('.') {
        return false;
    }
    pkg.split('.').all(|seg| {
        !seg.is_empty()
            && seg.chars().next().is_some_and(|c| c.is_ascii_alphabetic())
            && seg.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
    })
}

/// 包名对应的显示名（若在已知表中）。
pub fn display_name(package: &str) -> Option<&'static str> {
    KNOWN_APPS
        .iter()
        .find(|(pkg, _, _)| *pkg == package)
        .map(|(_, label, _)| *label)
}

/// 把应用名称或包名解析为 (显示名, 包名)。未知名称返回包名为空，由宿主按已安装应用标签匹配。
pub fn resolve(app: &str) -> (String, String) {
    let trimmed = app.trim();
    if valid_package_name(trimmed) && trimmed.is_ascii() {
        let label = display_name(trimmed).unwrap_or(trimmed);
        return (label.to_owned(), trimmed.to_owned());
    }
    let key = normalize(trimmed);
    for (pkg, label, aliases) in KNOWN_APPS {
        if aliases.iter().any(|a| normalize(a) == key) || normalize(label) == key {
            return ((*label).to_owned(), (*pkg).to_owned());
        }
    }
    (trimmed.to_owned(), String::new())
}

/// 根据文件名推断加密音乐应交给的应用包名。
pub fn preferred_package_for_path(path: &str) -> Option<&'static str> {
    let name = path.rsplit('/').next().unwrap_or(path).to_lowercase();
    // 兼容 QQ 音乐的复合后缀，如「xxx [mqms2].mgg2.flac」。
    if name.contains(".mgg") || name.contains(".mflac") || name.contains(".qmc") {
        return Some("com.tencent.qqmusic");
    }
    ENCRYPTED_AUDIO
        .iter()
        .find(|(ext, _)| name.ends_with(ext))
        .map(|(_, pkg)| *pkg)
}

/// 合法的应用名称输入（显示名或包名）。
pub fn valid_app_query(app: &str) -> bool {
    let t = app.trim();
    !t.is_empty() && t.chars().count() <= 60 && !t.chars().any(char::is_control)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_aliases_and_packages() {
        assert_eq!(resolve("QQ音乐").1, "com.tencent.qqmusic");
        assert_eq!(resolve(" qq 音乐 ").1, "com.tencent.qqmusic");
        assert_eq!(resolve("网易云").1, "com.netease.cloudmusic");
        assert_eq!(resolve("B站").1, "tv.danmaku.bili");
        assert_eq!(
            resolve("com.tencent.mm"),
            ("微信".into(), "com.tencent.mm".into())
        );
        assert_eq!(resolve("某个小众应用").1, "");
        assert!(!valid_package_name("com..x"));
        assert!(!valid_package_name("1com.x"));
    }

    #[test]
    fn routes_encrypted_music() {
        assert_eq!(
            preferred_package_for_path("Music/qqmusic/song/Adele - Someone [mqms2].mgg2.flac"),
            Some("com.tencent.qqmusic")
        );
        assert_eq!(
            preferred_package_for_path("a/b.ncm"),
            Some("com.netease.cloudmusic")
        );
        assert_eq!(
            preferred_package_for_path("a/b.kgm"),
            Some("com.kugou.android")
        );
        assert_eq!(preferred_package_for_path("a/b.mp3"), None);
    }
}
