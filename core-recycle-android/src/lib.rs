use std::sync::OnceLock;

use baidu_netdisk_rust::auth::UserAuth;
use baidu_netdisk_rust::netdisk::{NetdiskClient, RecycleBinItem};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum RecycleError {
    #[error("登录信息无效：{detail}")]
    LoginInvalid { detail: String },
    #[error("网络请求失败：{detail}")]
    Network { detail: String },
    #[error("网盘业务错误：{detail}")]
    ApiError { detail: String },
    #[error("回收站操作失败：{detail}")]
    Internal { detail: String },
}

#[derive(uniffi::Record)]
pub struct RecycleCredentials {
    pub uid: i64,
    pub bduss: String,
    pub ptoken: String,
    pub stoken: String,
    pub baiduid: String,
    pub passid: String,
    pub panpsc: String,
    pub csrf_token: String,
}

#[derive(uniffi::Record)]
pub struct RecycleEntry {
    pub fs_id: i64,
    pub path: String,
    pub filename: String,
    pub size: i64,
    pub is_dir: bool,
    pub delete_time: Option<i64>,
    pub remaining_days: Option<i64>,
    pub thumbnail_url: Option<String>,
}

fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("baidupcs-recycle")
            .enable_all()
            .build()
            .expect("failed to create recycle-bin runtime")
    })
}

static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();

fn user_auth(cred: &RecycleCredentials) -> Result<UserAuth, RecycleError> {
    if cred.bduss.is_empty() {
        return Err(RecycleError::LoginInvalid {
            detail: "BDUSS 为空，请先登录".into(),
        });
    }
    if cred.uid <= 0 {
        return Err(RecycleError::LoginInvalid {
            detail: "缺少 uid，请重新登录后再试".into(),
        });
    }
    let opt = |value: &str| (!value.is_empty()).then(|| value.to_string());
    let mut user = UserAuth::new(cred.uid as u64, String::new(), cred.bduss.clone());
    user.ptoken = opt(&cred.ptoken);
    user.stoken = opt(&cred.stoken);
    user.baiduid = opt(&cred.baiduid);
    user.passid = opt(&cred.passid);
    user.panpsc = opt(&cred.panpsc);
    user.csrf_token = opt(&cred.csrf_token);
    Ok(user)
}

fn map_error(error: impl std::fmt::Display) -> RecycleError {
    let detail = error.to_string();
    if detail.contains("API error") || detail.contains("errno") {
        RecycleError::ApiError { detail }
    } else if detail.contains("BDUSS") || detail.contains("bdstoken") {
        RecycleError::LoginInvalid { detail }
    } else if detail.contains("reqwest")
        || detail.contains("connect")
        || detail.contains("timed out")
    {
        RecycleError::Network { detail }
    } else {
        RecycleError::Internal { detail }
    }
}

impl From<RecycleBinItem> for RecycleEntry {
    fn from(item: RecycleBinItem) -> Self {
        Self {
            fs_id: item.fs_id.min(i64::MAX as u64) as i64,
            path: item.path,
            filename: item.server_filename,
            size: item.size.min(i64::MAX as u64) as i64,
            is_dir: item.isdir == 1,
            delete_time: item.delete_time,
            remaining_days: item.remaining_days,
            thumbnail_url: item.thumbnail_url,
        }
    }
}

/// Fetch one page from the recycle bin. `start` is a zero-based offset.
#[uniffi::export]
pub fn list_recycle_bin(
    cred: RecycleCredentials,
    start: i32,
    limit: i32,
) -> Result<Vec<RecycleEntry>, RecycleError> {
    let user = user_auth(&cred)?;
    let start = start.max(0) as u32;
    let limit = limit.clamp(1, 1000) as u32;
    let client = NetdiskClient::new(user).map_err(map_error)?;
    runtime().block_on(async {
        client.warmup_and_get_cookies().await.map_err(map_error)?;
        let entries = client
            .list_recycle_bin(start, limit)
            .await
            .map_err(map_error)?;
        let file_ids: Vec<u64> = entries
            .iter()
            .filter(|item| {
                item.isdir != 1
                    && matches!(item.category, 1 | 3)
                    && item.thumbnail_url.is_none()
            })
            .map(|item| item.fs_id)
            .collect();
        let mut thumbnails = std::collections::HashMap::new();
        for batch in file_ids.chunks(100) {
            if let Ok(meta) = client.filemetas_by_fs_ids(batch).await {
                for item in meta.list {
                    if let Some(url) = item
                        .thumbs
                        .and_then(baidu_netdisk_rust::netdisk::FileThumbs::preferred_url)
                    {
                        thumbnails.insert(item.fs_id, url);
                    }
                }
            }
        }
        Ok(entries
            .into_iter()
            .map(|mut item| {
                if item.thumbnail_url.is_none() {
                    item.thumbnail_url = thumbnails.get(&item.fs_id).cloned();
                }
                RecycleEntry::from(item)
            })
            .collect())
    })
}

/// Restore one recycle-bin item to its original path. Name conflicts are reported by Baidu.
#[uniffi::export]
pub fn restore_recycle_bin(
    cred: RecycleCredentials,
    fs_id: i64,
) -> Result<(), RecycleError> {
    restore_recycle_bin_many(cred, vec![fs_id])
}

#[uniffi::export]
pub fn restore_recycle_bin_many(
    cred: RecycleCredentials,
    fs_ids: Vec<i64>,
) -> Result<(), RecycleError> {
    let ids = valid_ids(fs_ids)?;
    let client = NetdiskClient::new(user_auth(&cred)?).map_err(map_error)?;
    runtime().block_on(async {
        client.warmup_and_get_cookies().await.map_err(map_error)?;
        for id in ids {
            client.restore_recycle_bin(id).await.map_err(map_error)?;
        }
        Ok(())
    })
}

#[uniffi::export]
pub fn delete_recycle_bin(cred: RecycleCredentials, fs_ids: Vec<i64>) -> Result<(), RecycleError> {
    let ids = valid_ids(fs_ids)?;
    let client = NetdiskClient::new(user_auth(&cred)?).map_err(map_error)?;
    runtime().block_on(async {
        client.warmup_and_get_cookies().await.map_err(map_error)?;
        client.delete_recycle_bin(&ids).await.map_err(map_error)
    })
}

#[uniffi::export]
pub fn clear_recycle_bin(cred: RecycleCredentials) -> Result<(), RecycleError> {
    let client = NetdiskClient::new(user_auth(&cred)?).map_err(map_error)?;
    runtime().block_on(async {
        client.warmup_and_get_cookies().await.map_err(map_error)?;
        client.clear_recycle_bin().await.map_err(map_error)
    })
}

fn valid_ids(ids: Vec<i64>) -> Result<Vec<u64>, RecycleError> {
    if ids.is_empty() || ids.iter().any(|id| *id <= 0) {
        return Err(RecycleError::Internal {
            detail: "回收站条目无效".into(),
        });
    }
    Ok(ids.into_iter().map(|id| id as u64).collect())
}

uniffi::setup_scaffolding!();
