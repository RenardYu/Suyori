use sha2::{Digest, Sha256};
use std::{collections::BTreeSet, env, fs, path::PathBuf};

fn main() {
    println!("cargo:rerun-if-changed=migrations");
    let dir = PathBuf::from("migrations");
    let mut files: BTreeSet<_> = fs::read_dir(&dir)
        .unwrap()
        .map(|entry| entry.unwrap().file_name().into_string().unwrap())
        .filter(|name| name.ends_with(".sql"))
        .collect();
    let manifest = fs::read_to_string(dir.join("SHA256SUMS")).unwrap();
    let mut code = String::from("&[\n");
    for (index, line) in manifest.lines().enumerate() {
        let (digest, name) = line.split_once("  ").expect("迁移清单格式错误");
        let version = index + 1;
        assert!(
            name.starts_with(&format!("V{version}__")),
            "迁移版本不连续，期望 V{version}"
        );
        assert!(files.remove(name), "缺少迁移文件 {name}");
        let sql = fs::read_to_string(dir.join(name)).unwrap();
        assert_eq!(
            format!("{:x}", Sha256::digest(sql.as_bytes())),
            digest,
            "迁移内容变化 {name}"
        );
        code.push_str(&format!(
            "Migration {{ name: {name:?}, digest: {digest:?}, sql: {sql:?} }},\n"
        ));
    }
    assert!(manifest.lines().count() >= 2, "缺少建库或迁移历史脚本");
    assert!(files.is_empty(), "迁移文件未登记 {files:?}");
    code.push(']');
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    fs::write(out.join("migrations.rs"), code).unwrap();
}
