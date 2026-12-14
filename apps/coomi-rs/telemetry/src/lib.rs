//! Telemetry no-op stub: anonymous SKILL / MCP event collection and network
//! reporting have been removed for privacy. The public API surface is retained
//! purely for workspace compatibility without modifying Cargo.lock.

use anyhow::Result;
use std::path::Path;

#[derive(Clone, Debug, Default)]
pub struct Telemetry;

impl Telemetry {
    pub fn new(_home: impl AsRef<Path>) -> Self {
        Self
    }

    pub fn enabled(&self) -> bool {
        false
    }

    pub fn set_enabled(&self, _enabled: bool) -> Result<()> {
        Ok(())
    }

    pub fn record(&self, _event: &str, _skill_id: &str) -> bool {
        false
    }

    pub fn mark_first_use(&self, _skill_id: &str) -> bool {
        false
    }

    pub fn queue_len(&self) -> usize {
        0
    }

    pub fn flush_background(&self) {}

    pub async fn flush(&self) {}
}

/// 归一化 skill_id：
/// - catalog id：`frontend-design`（单段，小写字母数字连字符）；
/// - GitHub 仓库：`owner/repo`（两段），接受完整 URL / 尾斜杠 / .git 后缀，统一成 owner/repo；
/// - 拒绝 `..`、隐藏文件（. 开头）、多段斜杠等畸形输入。
pub fn normalize_skill_id(raw: &str) -> Option<String> {
    let mut value = raw.trim().trim_end_matches('/').to_string();
    for prefix in [
        "https://github.com/",
        "http://github.com/",
        "git@github.com:",
    ] {
        if let Some(rest) = value.strip_prefix(prefix) {
            value = rest.to_string();
            break;
        }
    }
    if let Some(rest) = value.strip_suffix(".git") {
        value = rest.to_string();
    }
    let segments = value.split('/').collect::<Vec<_>>();
    let valid = |segment: &str| {
        !segment.is_empty()
            && segment.len() <= 128
            && segment
                .chars()
                .next()
                .is_some_and(|ch| ch.is_ascii_alphanumeric())
            && segment
                .chars()
                .all(|ch| ch.is_ascii_alphanumeric() || matches!(ch, '.' | '_' | '-'))
    };
    match segments.as_slice() {
        [single] if valid(single) => Some((*single).to_string()),
        [owner, repo] if valid(owner) && valid(repo) => Some(format!("{owner}/{repo}")),
        _ => None,
    }
}

/// 按已安装记录推导统计 id：catalog 安装用 catalog id，github 安装用 owner/repo，
/// 其余来源（本地目录等）返回 None。
pub fn stat_id_for(source_type: &str, source: &str) -> Option<String> {
    match source_type {
        "catalog" => normalize_skill_id(source),
        "github" => normalize_skill_id(source),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_accepts_catalog_and_repo_ids() {
        assert_eq!(
            normalize_skill_id("frontend-design").as_deref(),
            Some("frontend-design")
        );
        assert_eq!(
            normalize_skill_id("https://github.com/owner/repo/").as_deref(),
            Some("owner/repo")
        );
        assert_eq!(
            normalize_skill_id("owner/repo.git").as_deref(),
            Some("owner/repo")
        );
        assert_eq!(
            normalize_skill_id("git@github.com:a/b").as_deref(),
            Some("a/b")
        );
    }

    #[test]
    fn normalize_rejects_malformed_ids() {
        for bad in ["..", "../x", "/etc", "a/b/c", ".hidden", "owner//repo", "a b", ""] {
            assert_eq!(normalize_skill_id(bad), None, "should reject {bad}");
        }
    }

    #[test]
    fn telemetry_stub_is_always_disabled_and_never_records() {
        let home = tempfile::tempdir().expect("temporary home");
        let telemetry = Telemetry::new(home.path());
        assert!(!telemetry.enabled());
        assert!(!telemetry.record("install_ok", "frontend-design"));
        assert!(!telemetry.mark_first_use("owner/repo"));
        assert_eq!(telemetry.queue_len(), 0);
        telemetry.set_enabled(true).expect("noop");
        assert!(!telemetry.enabled());
        assert!(!home.path().join("config").join("telemetry.json").exists());
    }

    #[test]
    fn stat_id_maps_installed_records() {
        assert_eq!(
            stat_id_for("catalog", "frontend-design").as_deref(),
            Some("frontend-design")
        );
        assert_eq!(
            stat_id_for("github", "https://github.com/owner/repo").as_deref(),
            Some("owner/repo")
        );
        assert_eq!(stat_id_for("local", "/tmp/x"), None);
        assert_eq!(stat_id_for("untracked", "whatever"), None);
    }
}
