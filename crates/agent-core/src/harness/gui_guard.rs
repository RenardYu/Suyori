//! Android 混合 GUI Agent（Layer 3）的 Rust 确定性安全护栏：
//! 1. 敏感包名与界面关键字硬拦截（支付、银行、密码框、权限弹窗、CAPTCHA）
//! 2. Shizuku 命令白名单校验（阻断 Shell 注入与破坏性命令）

const SENSITIVE_PACKAGE_PREFIXES: &[&str] = &[
    "com.eg.android.AlipayGphone",
    "com.unionpay",
    "com.chinamworld",
    "com.icbc",
    "com.cmbchina",
    "com.android.bankabc",
    "com.pingan",
    "com.android.permissioncontroller",
    "com.google.android.permissioncontroller",
    "com.android.packageinstaller",
    "com.android.settings.password",
];

const SENSITIVE_KEYWORDS: &[&str] = &[
    "支付密码",
    "确认支付",
    "立即付款",
    "转账金额",
    "银行卡号",
    "验证码",
    "短信验证码",
    "captcha",
    "verify you are human",
    "recaptcha",
    "指纹支付",
    "面容支付",
    "输入密码",
    "授予权限",
];

/// 判断前台包名或界面摘要是否命中敏感拦截红线。
pub fn sensitive_screen_reason(package_name: &str, screen_summary: &str) -> Option<&'static str> {
    let pkg_lower = package_name.to_ascii_lowercase();
    for prefix in SENSITIVE_PACKAGE_PREFIXES {
        if pkg_lower.starts_with(&prefix.to_ascii_lowercase()) {
            return Some("金融/支付/系统授权应用受保护，已暂停自动操作并交回人工");
        }
    }
    if pkg_lower.contains("bank") || pkg_lower.contains("wallet") || pkg_lower.contains("pay") {
        return Some("金融/钱包类界面受保护，已暂停自动操作并交回人工");
    }
    let summary_lower = screen_summary.to_ascii_lowercase();
    for kw in SENSITIVE_KEYWORDS {
        if summary_lower.contains(&kw.to_ascii_lowercase()) {
            return Some("检测到支付/密码/验证码或权限敏感界面，已强制交回人工操作");
        }
    }
    None
}

/// 严格校验 Shizuku 命令白名单：仅允许只读查询或受控 am start，严禁管道、重定向、链式执行与系统破坏命令。
pub fn valid_shizuku_command(raw: &str) -> bool {
    let cmd = raw.trim();
    if cmd.is_empty() || cmd.len() > 256 {
        return false;
    }
    if cmd.chars().any(char::is_control) {
        return false;
    }
    // 禁止任何 Shell 元字符或路径遍历
    if cmd.contains([
        ';', '|', '&', '$', '`', '>', '<', '\n', '\r', '(', ')', '{', '}',
    ]) {
        return false;
    }
    let allowed_prefixes = [
        "pm list packages",
        "dumpsys window displays",
        "dumpsys activity top",
        "dumpsys battery",
        "settings get ",
        "am start -a ",
        "am start -n ",
    ];
    allowed_prefixes.iter().any(|p| cmd.starts_with(p))
}
