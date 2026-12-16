// BaiduPCS-Rust 核心层 Android 绑定（UniFFI）
//
// 最小垂直切片：verify_login（BDUSS 校验 + 用户信息）、list_files（网盘目录列表）、
// get_download_url（取下载直链，只给链接不落盘）、download_file（复用核心 DownloadEngine
// 独立下载模式，把文件真正写到本地真实路径）、QrLogin（扫码登录，取链之外的第二条登录路）。
// 内部直接复用 backend（baidu-netdisk-rust）的 CookieLoginAuth / NetdiskClient / DownloadEngine，
// 不复制任何业务逻辑；后续模块（上传/转存…）按同样模式增量加接口。

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock};

use baidu_netdisk_rust::auth::constants::USER_AGENT;
use baidu_netdisk_rust::auth::{CookieLoginAuth, QRCode, QRCodeAuth, QRCodeStatus, Uid, UserAuth};
use baidu_netdisk_rust::config::VipType;
use baidu_netdisk_rust::downloader::{DownloadEngine, DownloadTask, TaskStatus};
use baidu_netdisk_rust::netdisk::client::validate_filename;
use baidu_netdisk_rust::netdisk::{
    FileOperationItem, FileOperationOutcome, NetdiskClient, OnDup, RenameItem,
};
use baidu_netdisk_rust::autobackup::config::EncryptionAlgorithm;
use baidu_netdisk_rust::encryption::EncryptionService;
use baidu_netdisk_rust::transfer::{ShareKind, SharePageInfo, SharedFileInfo};
use baidu_netdisk_rust::uploader::{
    PcsServerHealthManager, RapidUploadChecker, UploadChunkManager, UploadConflictStrategy,
    UploadEngine, UploadTask, UploadTaskStatus,
};
use tokio::sync::{Mutex, Semaphore};
use tokio_util::sync::CancellationToken;

/// 全局 tokio 运行时：Kotlin 侧在 IO 线程调用，这里 block_on 驱动 async 核心。
///
/// worker 数取 4：download_file 走 DownloadEngine 的独立下载模式，内部会为每个分片
/// `tokio::spawn` 一个任务（并发上限由传入的 Semaphore 控制），多几根线程能让分片真正并行。
static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();

fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(4)
            .thread_name("baidupcs-core")
            .enable_all()
            .build()
            .expect("failed to create tokio runtime")
    })
}

/// 对外错误（映射为 Kotlin 异常，detail 可直接展示给用户）
///
/// 字段名刻意用 `detail` 而非 `message`：uniffi 0.32 生成的 Kotlin 代码里
/// 错误变体若带 `message` 字段，会与 Throwable 的 `message` 冲突（val message
/// 重复声明 + 缺 override），Kotlin 2.2 编译直接报错。
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    /// 凭证无效/缺失（BDUSS 过期、Cookie 不完整）
    #[error("LoginInvalid: {detail}")]
    LoginInvalid { detail: String },
    /// 网络请求失败
    #[error("Network: {detail}")]
    Network { detail: String },
    /// 百度 API 返回业务错误
    #[error("ApiError: {detail}")]
    ApiError { detail: String },
    /// 其它内部错误
    #[error("Internal: {detail}")]
    Internal { detail: String },
    /// 传输被中止（用户取消或暂停）：引擎已停止但**本地工件保留**，
    /// 由 Kotlin 侧按登记的用户意图分流——暂停→置 PAUSED 可续传，取消→删工件置终态。
    /// 单独一个变体是为了让 Service 绝不把「中止」误当成功去收尾（rename/拷贝半成品）。
    #[error("Cancelled: {detail}")]
    Cancelled { detail: String },
}

fn to_core_error(e: anyhow::Error) -> CoreError {
    let msg = format!("{:#}", e);
    // NetdiskClient 的业务错误统一以 "API error {errno}: ..." 或中文 "百度 API 错误 {errno}: ..." 形式 bail
    if msg.contains("API error") || msg.contains("API 错误") || msg.contains("errno") {
        CoreError::ApiError { detail: msg }
    } else if msg.contains("reqwest") || msg.contains("connect") || msg.contains("timed out") {
        CoreError::Network { detail: msg }
    } else if msg.contains("BDUSS") {
        CoreError::LoginInvalid { detail: msg }
    } else {
        CoreError::Internal { detail: msg }
    }
}

/// 账号信息（verify_login 返回，凭证之外的核心展示字段）
#[derive(uniffi::Record)]
pub struct AccountInfo {
    pub uid: i64,
    pub username: String,
    pub nickname: Option<String>,
    pub avatar_url: Option<String>,
    /// 0=普通 1=会员 2=超级会员
    pub vip_type: i32,
    pub total_space: i64,
    pub used_space: i64,
}

/// 网盘文件/目录条目（对齐 backend FileItem，字段裁剪到列表展示所需）
#[derive(uniffi::Record)]
pub struct FileEntry {
    pub fs_id: i64,
    pub path: String,
    pub filename: String,
    pub size: i64,
    pub is_dir: bool,
    pub md5: Option<String>,
    /// 服务器修改时间（unix 秒）
    pub server_mtime: i64,
    /// 百度文件类别：0目录/1视频/2音频/3图片/4文档/5应用/6其他/7种子（对齐 backend FileItem.category）
    pub category: i32,
    /// 百度签名缩略图 URL（过期后需通过刷新列表获取新地址）
    pub thumbnail_url: Option<String>,
}


/// 用 WebView 抓取的原始 Cookie 串验证登录并获取用户信息。
///
/// `raw_cookies`：`"BDUSS=..; STOKEN=..; ..."` 格式（BaiduCredentials.rawCookie）。
/// 失败时抛 `LoginInvalid`（BDUSS 缺失/过期）。
///
/// 容量单独走 `/api/quota`：登录用的 `membership/user/info` 不返回 total/used，
/// 取配额失败只让容量为 0，不影响登录结果。
#[uniffi::export]
pub fn verify_login(raw_cookies: String) -> Result<AccountInfo, CoreError> {
    let auth = runtime()
        .block_on(async {
            let mut auth = CookieLoginAuth::new()?
                .login_with_cookies(&raw_cookies)
                .await?;
            if let Ok(client) = NetdiskClient::new(auth.clone()) {
                if let Ok((total, used)) = client.fetch_quota().await {
                    auth.total_space = Some(total);
                    auth.used_space = Some(used);
                }
            }
            Ok::<_, anyhow::Error>(auth)
        })
        .map_err(to_core_error)?;
    Ok(account_info_of(&auth))
}

fn account_info_of(auth: &UserAuth) -> AccountInfo {
    AccountInfo {
        uid: auth.uid as i64,
        username: auth.username.clone(),
        nickname: auth.nickname.clone(),
        avatar_url: auth.avatar_url.clone(),
        vip_type: auth.vip_type.unwrap_or(0) as i32,
        total_space: auth.total_space.unwrap_or(0) as i64,
        used_space: auth.used_space.unwrap_or(0) as i64,
    }
}

/// 凭证入参：与 BaiduCredentials 字段一一对应，缺失传空串。
///
/// 由 Kotlin 侧从 EncryptedSharedPreferences 读出后逐字段传入，
/// 核心自己拼 UserAuth，不再回读原始 Cookie（避免分隔符歧义）。
#[derive(uniffi::Record)]
pub struct Credentials {
    /// 百度 uid（数字 ID）：Locate 取链的签名 rand 要把 uid 参与 SHA1，0 表示未知。
    ///
    /// 不能让核心代推：推一次就得走一次 `verify_login`（多一个网络往返，还得回读 rawCookie）。
    /// Kotlin 侧首次取链前补一次然后落盘（见 `CoreBridge.ensureUid`），之后就一路直接传过来。
    pub uid: i64,
    pub bduss: String,
    pub ptoken: String,
    pub stoken: String,
    pub baiduid: String,
    pub passid: String,
    pub panpsc: String,
    pub csrf_token: String,
}

fn build_user_auth(cred: &Credentials) -> Result<UserAuth, CoreError> {
    if cred.bduss.is_empty() {
        return Err(CoreError::LoginInvalid {
            detail: "BDUSS 为空，请先完成登录".into(),
        });
    }
    let opt = |s: &str| (!s.is_empty()).then(|| s.to_string());
    let mut auth = UserAuth::new(cred.uid.max(0) as u64, String::new(), cred.bduss.clone());
    auth.ptoken = opt(&cred.ptoken);
    auth.stoken = opt(&cred.stoken);
    auth.baiduid = opt(&cred.baiduid);
    auth.passid = opt(&cred.passid);
    auth.panpsc = opt(&cred.panpsc);
    auth.csrf_token = opt(&cred.csrf_token);
    Ok(auth)
}

/// 列目录：`dir` 如 "/" 或 "/视频"，`page` 从 1 开始。
///
/// `order` = name/size/time，`desc` = 是否降序（**服务端整目录排序**，
/// 非当前分页内排序——故分页拉取的每页都是全局正确序的切片）。空/非法 `order` 兜底 name。
///
/// 复用 NetdiskClient::get_file_list_ordered（xpan/file?method=list 带 order/desc，BDUSS 鉴权）。
#[uniffi::export]
pub fn list_files(
    cred: Credentials,
    dir: String,
    page: i32,
    page_size: i32,
    order: String,
    desc: bool,
) -> Result<Vec<FileEntry>, CoreError> {
    let order = match order.as_str() {
        "size" | "time" => order,
        _ => "name".to_string(),
    };
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let list = runtime()
        .block_on(async {
            client
                .get_file_list_ordered(&dir, page as u32, page_size as u32, &order, desc)
                .await
        })
        .map_err(to_core_error)?;
    Ok(list
        .list
        .into_iter()
        .map(|f| FileEntry {
            fs_id: f.fs_id as i64,
            path: f.path,
            filename: f.server_filename,
            size: f.size as i64,
            is_dir: f.isdir == 1,
            md5: f.md5,
            server_mtime: f.server_mtime,
            category: f.category,
            thumbnail_url: f
                .thumbs
                .and_then(baidu_netdisk_rust::netdisk::FileThumbs::preferred_url),
        })
        .collect())
}

/// 按关键词搜索网盘文件（全盘递归，不限当前目录）。
///
/// 复用 `NetdiskClient::search_files`（`pan.baidu.com/api/search`，BDUSS 鉴权、无需 bdstoken，
/// 与 [list_files] 同一条鉴权路径）。返回把 `list` 与 `contentlist` 合并、按 `path`
/// 去重后的条目，字段映射与 [list_files] 完全同源（均走 `FileItem`）。
///
/// `recursion` 传 1 = 递归全盘（与 Web 端默认一致）；`page` 从 1 开始。
#[uniffi::export]
pub fn search_files(
    cred: Credentials,
    key: String,
    page: i32,
    num: i32,
    recursion: i32,
) -> Result<Vec<FileEntry>, CoreError> {
    if key.trim().is_empty() {
        return Err(CoreError::Internal {
            detail: "搜索关键词不能为空".into(),
        });
    }
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let resp = runtime()
        .block_on(async {
            client
                .search_files(&key, page as u32, num as u32, recursion)
                .await
        })
        .map_err(to_core_error)?;
    // 合并 list + contentlist，按 path 去重（保持接口返回的先后顺序）
    let mut seen = std::collections::HashSet::new();
    let mut out = Vec::new();
    for f in resp.list.into_iter().chain(resp.contentlist) {
        if seen.insert(f.path.clone()) {
            out.push(FileEntry {
                fs_id: f.fs_id as i64,
                path: f.path,
                filename: f.server_filename,
                size: f.size as i64,
                is_dir: f.isdir == 1,
                md5: f.md5,
                server_mtime: f.server_mtime,
                category: f.category,
                thumbnail_url: f
                    .thumbs
                    .and_then(baidu_netdisk_rust::netdisk::FileThumbs::preferred_url),
            });
        }
    }
    Ok(out)
}

/// 分类列表拉取（同百度官方 app 分类 tab 语义：以 `dir` 为作域根递归拉该类型文件）。
///
/// 复用 `NetdiskClient::list_by_category`（`xpan/multimedia?method=categorylist`，BDUSS 鉴权），
/// 返回体与 [list_files] 完全同源（均走 `FileItem`），故直接复用 `FileEntry`。
///
/// `category` 为类型串：1视频/2音频/3图片/4文档/5应用/6其他/7种子（可逗号合并，空串=全类）。
/// `dir` 为作域根目录（如 `"/"` 或 `"/视频"`）；内部固定 `recursion=true`，与百度 app 行为对齐——
/// `dir` 及其**全部子孙目录**中该类型的文件都会拉到（同层与深层一同混排，列表项依 `path` 展示所在目录）。
///
/// 对上层暴露与 [list_files] 一致的 `page`（从 1 起）/`page_size` 语义，内部换算成
/// 百度要求的偏移分页（`start = (page-1)*page_size`、`limit = page_size`）。
///
/// `order` = name/size/time，`desc` = 是否降序（**服务端当前作域内递归排序**，与 [list_files] 语义对齐；
/// 空/非法 `order` 兜底 time，因为分类浏览默认看最新）。百度硬上限 `limit ≤ 1000`，超上限会被截。
#[uniffi::export]
pub fn list_by_category(
    cred: Credentials,
    category: String,
    dir: String,
    page: i32,
    page_size: i32,
    order: String,
    desc: bool,
) -> Result<Vec<FileEntry>, CoreError> {
    let page = page.max(1);
    let page_size = page_size.max(1);
    let start = (page as u32 - 1) * page_size as u32;
    let order = match order.as_str() {
        "size" | "name" => order,
        _ => "time".to_string(),
    };
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let list = runtime()
        .block_on(async {
            client
                .list_by_category(&category, &dir, true, start, page_size as u32, &order, desc)
                .await
        })
        .map_err(to_core_error)?;
    Ok(list
        .list
        .into_iter()
        .map(|f| FileEntry {
            fs_id: f.fs_id as i64,
            path: f.path,
            filename: f.server_filename,
            size: f.size as i64,
            is_dir: f.isdir == 1,
            md5: f.md5,
            server_mtime: f.server_mtime,
            category: f.category,
            thumbnail_url: f
                .thumbs
                .and_then(baidu_netdisk_rust::netdisk::FileThumbs::preferred_url),
        })
        .collect())
}

/// 取下载直链（locate 模式）：**只返回链接，不落盘**。
///
/// 直接复用 `NetdiskClient::get_download_url`：内部调 `pcs.baidu.com/rest/2.0/pcs/file
/// ?method=locatedownload`（`LocateSign` 签名，只带 BDUSS cookie，不需 bdstoken），
/// 并包含「跳过 nb.cache 劣链」的选链逻辑与偶发风控（errno=8012/9019）的退避重试。
///
/// `dlink_prefer` 固定传 0：多链接轮转属于下载引擎的事，本切片不预支。
#[uniffi::export]
pub fn get_download_url(cred: Credentials, path: String) -> Result<String, CoreError> {
    let user = build_user_auth(&cred)?;
    // 先给明确文案：否则走到下面的 `uid()==0` 分支只会得到一句“UID 未设置”的内部错误
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，无法生成 Locate 签名，请重新登录".into(),
        });
    }
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    runtime()
        .block_on(async { client.get_download_url(&path, 0).await })
        .map_err(to_core_error)
}

// ==================== 在线播放：转码流（m3u8 分片） ====================

/// 拉分片用的 HTTP 客户端（分片 URL 自带 sign，不需要 Cookie/Range）。
///
/// 连接池在这里有意义：一次播放要连着拉几十上百个 250KB–1.2MB 的分片，
/// 复用 keep-alive 连接比每次重付 TCP+TLS（真机实测 ~280ms）快得多。
static STREAM_HTTP: OnceLock<reqwest::Client> = OnceLock::new();

fn stream_client() -> &'static reqwest::Client {
    STREAM_HTTP.get_or_init(|| {
        reqwest::Client::builder()
            .user_agent(WEB_UA)
            .connect_timeout(std::time::Duration::from_secs(15))
            .pool_max_idle_per_host(8)
            .pool_idle_timeout(std::time::Duration::from_secs(90))
            .build()
            .expect("failed to build streaming client")
    })
}

/// 网页端 UA。`/pfile/video` 页面与 `/api/streaming` 都是网页接口，用客户端 UA 大概率被判非法来源。
const WEB_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36";

/// 网页接口客户端（与 [stream_client] 分开是为了各自独立的连接池，互不挤占）。
static WEB_HTTP: OnceLock<reqwest::Client> = OnceLock::new();

fn web_client() -> &'static reqwest::Client {
    WEB_HTTP.get_or_init(|| {
        reqwest::Client::builder()
            .user_agent(WEB_UA)
            .connect_timeout(std::time::Duration::from_secs(15))
            .pool_max_idle_per_host(8)
            .pool_idle_timeout(std::time::Duration::from_secs(90))
            .build()
            .expect("failed to build web client")
    })
}

/// 从 `/pfile/video` 的 HTML 里抠 96 位十六进制的 `jsToken`。
///
/// 页面里的内联脚本是 URL 编码的：`jsToken%20%3D%20a%7D%3Bfn%28%22<96 hex>%22%29`，
/// 所以先按 `fn%28%22`（`fn("`）定位，取紧随其后的 96 个十六进制字符；
/// 定位不到时退化为「扫描最长十六进制连续段，取末 96 位」（`%22` 的 `22` 会被并进段里）。
fn find_js_token(html: &str) -> Option<String> {
    let bytes = html.as_bytes();
    for marker in ["fn%28%22", "fn(\""] {
        if let Some(pos) = html.find(marker) {
            let start = pos + marker.len();
            let end = start + 96;
            if end <= bytes.len() && bytes[start..end].iter().all(u8::is_ascii_hexdigit) {
                return Some(html[start..end].to_string());
            }
        }
    }
    let mut run_start: Option<usize> = None;
    for (i, b) in bytes.iter().enumerate() {
        if b.is_ascii_hexdigit() {
            run_start.get_or_insert(i);
        } else if let Some(s) = run_start.take() {
            if i - s >= 96 {
                return Some(html[i - 96..i].to_string());
            }
        }
    }
    run_start
        .filter(|s| bytes.len() - s >= 96)
        .map(|_| html[bytes.len() - 96..].to_string())
}

/// 带 Cookie 的简单 GET（网页接口用），返回 `(状态码, 正文)`。
async fn web_get(url: &str, cookie: &str) -> Result<(u16, String), CoreError> {
    let mut req = web_client().get(url).header("Accept", "*/*");
    if !cookie.is_empty() {
        req = req.header("Cookie", cookie);
    }
    let resp = req.send().await.map_err(|e| CoreError::Network {
        detail: format!("请求百度网页失败：{e}"),
    })?;
    let status = resp.status().as_u16();
    let text = resp.text().await.map_err(|e| CoreError::Network {
        detail: format!("读取百度网页响应失败：{e}"),
    })?;
    Ok((status, text))
}

/// 取「转码流」播放列表（m3u8），成功时返回**整个 m3u8 文本**。
///
/// ## 为什么不是直链
/// 原文件直链（`locatedownload`）的 CDN 对 `Range` 有 4MB 硬上限且单流只有 0.3–1.4MB/s；
/// 网页端播的是**转码产物**（`bdcm06.baidupcs.com/video/netdisk-videotran-xxx`），
/// 按 ~2 秒一片切开、接受任意区间、实测 3.5–7.7MB/s（2026-11-01 实测）。
///
/// ## 链路（全部为网页接口，与 App 内 BDUSS 通用）
/// 1. `GET /pfile/video?path=…` → HTML 里抠 `jsToken`（96 位 hex，服务端下发）
/// 2. `GET /api/gettemplatevariable?fields=["bdstoken"]` → `bdstoken`
/// 3. `GET /api/streaming?app_id/channel/clienttype/web/isplayer/check_blue/bdstoken/path/vip/
///    jsToken/type` → `#EXTM3U`（每片的 `sign`/`slice_md5` 都写在 URL 里，**无需本地签名**）
///
/// 缺 `jsToken` 时该接口只回广告决策 JSON（`{"errno":0,"adTime":0,…}`），这也是最初
/// 「带凭证仍 errno=2」的原因。`type` 按 1080→720→480 逐档降级。
///
/// ## 时效
/// m3u8 里的 `time=` 是签发时间戳，**不能缓存**：每次播放都要重新取一次。
#[uniffi::export]
pub fn get_streaming_playlist(
    cred: Credentials,
    path: String,
    vip: i32,
    cookie: String,
) -> Result<String, CoreError> {
    if cred.bduss.is_empty() && cookie.is_empty() {
        return Err(CoreError::LoginInvalid {
            detail: "BDUSS 为空，请先完成登录".into(),
        });
    }
    // 优先用调用方给的完整 Cookie 串（网页登录态还带 STOKEN/PANPSC 等），缺省时按字段拼
    let cookie = if cookie.trim().is_empty() {
        let mut parts = vec![format!("BDUSS={}", cred.bduss)];
        if !cred.stoken.is_empty() {
            parts.push(format!("STOKEN={}", cred.stoken));
        }
        if !cred.baiduid.is_empty() {
            parts.push(format!("BAIDUID={}", cred.baiduid));
        }
        parts.join("; ")
    } else {
        cookie
    };
    runtime().block_on(async move { streaming_playlist_inner(&cookie, &path, vip).await })
}

async fn streaming_playlist_inner(cookie: &str, path: &str, vip: i32) -> Result<String, CoreError> {
    // 1) jsToken：网页播放页的内联脚本里
    let page_url = {
        let mut url = reqwest::Url::parse("https://pan.baidu.com/pfile/video").map_err(|e| {
            CoreError::Internal {
                detail: format!("URL 构造失败：{e}"),
            }
        })?;
        url.query_pairs_mut().append_pair("path", path);
        url.to_string()
    };
    let (status, html) = web_get(&page_url, cookie).await?;
    let js_token = find_js_token(&html).ok_or_else(|| CoreError::Internal {
        detail: format!(
            "网页播放页没有 jsToken（HTTP {status}，{} 字节）——多半是登录态失效",
            html.len()
        ),
    })?;

    // 2) bdstoken
    let tpl_url = {
        let mut url = reqwest::Url::parse("https://pan.baidu.com/api/gettemplatevariable")
            .map_err(|e| CoreError::Internal {
                detail: format!("URL 构造失败：{e}"),
            })?;
        url.query_pairs_mut()
            .append_pair("fields", r#"["bdstoken"]"#);
        url.to_string()
    };
    let (_, body) = web_get(&tpl_url, cookie).await?;
    let bdstoken = serde_json::from_str::<serde_json::Value>(&body)
        .ok()
        .and_then(|v| {
            v.get("result")
                .and_then(|r| r.get("bdstoken"))
                .or_else(|| v.get("bdstoken"))
                .and_then(|t| t.as_str())
                .map(str::to_string)
        })
        .filter(|t| !t.is_empty())
        .ok_or_else(|| CoreError::Internal {
            detail: format!(
                "拿不到 bdstoken：{}",
                body.chars().take(200).collect::<String>()
            ),
        })?;

    // 3) /api/streaming：清晰度逐档降级；31341 表示转码还没就绪，等 2 秒重试
    let mut last = String::from("（无响应）");
    for kind in ["M3U8_AUTO_1080", "M3U8_AUTO_720", "M3U8_AUTO_480"] {
        let url = {
            let mut url =
                reqwest::Url::parse("https://pan.baidu.com/api/streaming").map_err(|e| {
                    CoreError::Internal {
                        detail: format!("URL 构造失败：{e}"),
                    }
                })?;
            url.query_pairs_mut()
                .append_pair("app_id", "250528")
                .append_pair("channel", "chunlei")
                .append_pair("clienttype", "0")
                .append_pair("web", "1")
                .append_pair("isplayer", "1")
                .append_pair("check_blue", "1")
                .append_pair("bdstoken", &bdstoken)
                .append_pair("path", path)
                .append_pair("vip", &vip.max(0).to_string())
                .append_pair("trans", "")
                .append_pair("jsToken", &js_token)
                .append_pair("type", kind);
            url.to_string()
        };
        for attempt in 0..3 {
            let (status, text) = web_get(&url, cookie).await?;
            if status == 200 && text.trim_start().starts_with("#EXTM3U") {
                // `M3U8_AUTO_*` 可能给的是「多档主列表」（#EXT-X-STREAM-INF 后面跟一档的地址），
                // 真正带 #EXTINF + 分片的是它的子列表；在这里就地再取一层，Kotlin 侧只认分片列表。
                return Ok(resolve_master_playlist(text, cookie).await);
            }
            last = format!(
                "type={kind} HTTP {status} {}",
                text.chars().take(200).collect::<String>()
            );
            if text.contains("31341") && attempt < 2 {
                tokio::time::sleep(std::time::Duration::from_secs(2)).await;
                continue;
            }
            break;
        }
    }
    Err(CoreError::Internal {
        detail: format!("转码流不可用：{last}"),
    })
}

/// 主(master)播放列表 → 子(media)播放列表。不是主列表就原样返回。
///
/// 主列表里没有 `range=`，只有 `#EXT-X-STREAM-INF` + 一行子列表地址（可能是相对路径）。
async fn resolve_master_playlist(text: String, cookie: &str) -> String {
    let mut current = text;
    for _ in 0..2 {
        if !current.contains("#EXT-X-STREAM-INF") {
            return current;
        }
        let variant = current
            .lines()
            .skip_while(|l| !l.trim_start().starts_with("#EXT-X-STREAM-INF"))
            .skip(1)
            .map(str::trim)
            .find(|l| !l.is_empty() && !l.starts_with('#'));
        let Some(variant) = variant else { return current };
        let url = if variant.starts_with("http") {
            variant.to_string()
        } else if variant.starts_with('/') {
            format!("https://pan.baidu.com{variant}")
        } else {
            format!("https://pan.baidu.com/{variant}")
        };
        match web_get(&url, cookie).await {
            Ok((200, body)) if body.trim_start().starts_with("#EXTM3U") => current = body,
            _ => return current,
        }
    }
    current
}

/// 直接 GET 一个 URL 并返回原始字节（转码分片用：分片 URL 自带 sign，**不需要 Cookie、不需要 Range**）。
#[uniffi::export]
pub fn fetch_url_bytes(url: String) -> Result<Vec<u8>, CoreError> {
    runtime().block_on(async move {
        let resp = stream_client()
            .get(&url)
            .header("Accept", "*/*")
            .send()
            .await
            .map_err(|e| CoreError::Network {
                detail: format!("分片请求失败：{e}"),
            })?;
        let status = resp.status();
        if !status.is_success() {
            return Err(CoreError::Network {
                detail: format!("分片请求被拒：HTTP {status}"),
            });
        }
        let bytes = resp.bytes().await.map_err(|e| CoreError::Network {
            detail: format!("读取分片响应失败：{e}"),
        })?;
        Ok(bytes.to_vec())
    })
}

// ==================== 离线下载（云添加：http/https/磁力/ed2k → 存到网盘） ====================

/// 离线下载任务（映射 backend `CloudDlTaskInfo`，字段裁剪到手机展示所需）。
///
/// `status` 为百度状态码 0-7（0=成功 1=进行中 2=系统错误 3=资源不存在 4=超时 5=下载失败
/// 6=空间不足 7=已取消），`status_text` 已是中文描述；进度用 `finished_size`/`file_size` 自算。
#[derive(uniffi::Record)]
pub struct CloudDlTask {
    pub task_id: i64,
    pub status: i32,
    pub status_text: String,
    pub task_name: String,
    pub source_url: String,
    pub save_path: String,
    pub file_size: i64,
    pub finished_size: i64,
    pub create_time: i64,
}

fn cloud_dl_task_of(t: baidu_netdisk_rust::netdisk::CloudDlTaskInfo) -> CloudDlTask {
    CloudDlTask {
        task_id: t.task_id,
        status: t.status,
        status_text: t.status_text,
        task_name: t.task_name,
        source_url: t.source_url,
        save_path: t.save_path,
        file_size: t.file_size,
        finished_size: t.finished_size,
        create_time: t.create_time,
    }
}

/// 添加离线下载任务：`source_url` 支持 http/https/磁力/ed2k，`save_path` 为网盘目录（如 `/离线下载`）。
///
/// 复用 `NetdiskClient::cloud_dl_add_task`（`services/cloud_dl?method=add_task`，BDUSS + csrf 鉴权，
/// 磁力链接已在核心侧做 Base32→hex 归一）。返回新建任务 id。阻塞网络调用。
#[uniffi::export]
pub fn cloud_dl_add_task(
    cred: Credentials,
    source_url: String,
    save_path: String,
) -> Result<i64, CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    runtime()
        .block_on(async { client.cloud_dl_add_task(&source_url, &save_path).await })
        .map_err(to_core_error)
}

/// 列出离线下载任务（全部状态，用作任务页的刷新/轮询数据源）。
#[uniffi::export]
pub fn cloud_dl_list_task(cred: Credentials) -> Result<Vec<CloudDlTask>, CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let list = runtime()
        .block_on(async { client.cloud_dl_list_task().await })
        .map_err(to_core_error)?;
    Ok(list.into_iter().map(cloud_dl_task_of).collect())
}

/// 取消一个进行中的离线下载任务（method=cancel_task）。
#[uniffi::export]
pub fn cloud_dl_cancel_task(cred: Credentials, task_id: i64) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    runtime()
        .block_on(async { client.cloud_dl_cancel_task(task_id).await })
        .map_err(to_core_error)
}

/// 删除一个离线下载任务记录（method=delete_task）。
#[uniffi::export]
pub fn cloud_dl_delete_task(cred: Credentials, task_id: i64) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    runtime()
        .block_on(async { client.cloud_dl_delete_task(task_id).await })
        .map_err(to_core_error)
}

/// 清空所有离线下载任务记录（method=clear_task），返回清理条数。
#[uniffi::export]
pub fn cloud_dl_clear_task(cred: Credentials) -> Result<i32, CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    runtime()
        .block_on(async { client.cloud_dl_clear_task().await })
        .map_err(to_core_error)
}

/// 单文件并发分片上限（下载专用 Semaphore 的许可数）。
///
/// DownloadEngine 独立下载模式下，`download_chunks` 会为每个分片 `spawn` 一个任务、
/// 各自先 `acquire_owned` 一个许可——这个值就是同时飞多少个分片。取 10 与 SVIP 常见
/// 线程档相当；真正的按 VIP 裁剪在核心侧，这里只给一个不拖后腿的宽松上限。
const DOWNLOAD_MAX_PARALLEL: usize = 10;

// ==================== 传输控制句柄（暂停/取消） ====================

/// 跨 FFI 边界的传输控制句柄：Kotlin 先建好，随 `download_file`/`upload_file` 传入，
/// 再从另一线程调 `pause()`/`resume()`/`cancel()`。
///
/// **为什么需要 Object**：两个传输 FFI 都是阻塞调用（整文件传完才返回），运行中唯一的
/// 外部通道就是共享的控制对象——与 [QrLogin] 同构，但不带网络状态，纯原子标志。
///
/// 语义（三标志×两引擎的落点）：
/// - 上传：`paused` 注入引擎派发循环（暂停时引擎保活、uploadid/分片态在内存，`resume()` 即续），
///   `cancel` 才中止整个上传——上传暂停**不碰令牌**：CancellationToken 不可逆，
///   一取消就再也醒不了，保活模态只能靠原子暂停位；
/// - 下载：引擎无暂停位，`pause()`/`cancel()` 都触发 `stop` 令牌停止落盘线程；
///   已下分片留在 `.downloading` + WAL 里，「继续」= 重新调 `download_file(resume=true)` 续传。
///
/// 中止后的返回值：传输函数检测到对应令牌已触发即返回 [CoreError::Cancelled]，
/// Kotlin 按登记的意图（暂停 or 取消）分流处置——本句柄不区分意图，避免核心掺和 UI 语义。
#[derive(uniffi::Object)]
pub struct TransferControl {
    /// 硬取消令牌（不可逆）：上传引擎拿它中止
    cancel: CancellationToken,
    /// 中止令牌（cancel ∪ pause）：下载引擎无暂停位，两个意图都走它停线程
    stop: CancellationToken,
    /// 暂停位（可逆）：上传引擎派发循环轮询它
    paused: Arc<AtomicBool>,
}

#[uniffi::export]
impl TransferControl {
    #[uniffi::constructor]
    pub fn new() -> Self {
        let cancel = CancellationToken::new();
        // stop 必须是 cancel 的**子令牌**而非 clone：clone 共享同一份取消状态，
        // 那样 pause() 翻 stop 会连带翻掉上传引擎的硬取消令牌（真机实测：暂停=直接中止）；
        // 子令牌方向正确——取消父自动传播到子（cancel 联动 stop），单翻子不影响父（暂停保活）
        Self {
            stop: cancel.child_token(),
            cancel,
            paused: Arc::new(AtomicBool::new(false)),
        }
    }

    /// 请求暂停（下载 = 停止传输并保留断点；上传 = 引擎保活挂起派发，`resume()` 即续）
    pub fn pause(&self) {
        self.paused.store(true, Ordering::SeqCst);
        self.stop.cancel();
    }

    /// 撤销暂停（仅上传的引擎保活模式有意义；已硬取消则无效）
    pub fn resume(&self) {
        if !self.cancel.is_cancelled() {
            self.paused.store(false, Ordering::SeqCst);
        }
    }

    /// 请求取消（不可逆；cancel 子令牌 stop 自动跟随，上传/下载两头都中断）
    pub fn cancel(&self) {
        self.cancel.cancel();
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancel.is_cancelled()
    }

    pub fn is_paused(&self) -> bool {
        self.paused.load(Ordering::SeqCst)
    }
}

/// 供同 crate 的 FFI 函数直读的内部句柄访问器（**不导出**：
/// `CancellationToken`/`Arc<AtomicBool>` 非 UniFFI 可跨界类型，只在 Rust 侧共享）
impl TransferControl {
    /// 下载引擎用的中止令牌（cancel 或 pause 任一触发即停）
    pub fn stop_token(&self) -> CancellationToken {
        self.stop.clone()
    }

    /// 上传引擎用的硬取消令牌（只有 cancel() 触发；暂停不碰它，保留可续活的引擎）
    pub fn cancel_token(&self) -> CancellationToken {
        self.cancel.clone()
    }

    /// 上传引擎派发循环轮询的暂停位（同 crate 内直接共享 Arc）
    pub fn pause_flag(&self) -> Arc<AtomicBool> {
        self.paused.clone()
    }
}

/// 下载进度回调：由 Kotlin 侧实现，核心在 [download_file] 期间约每 500ms 读一次共享任务态后回调。
///
/// **为什么走「轮询 DownloadTask」而非「往引擎塞回调」**：进度的真源是引擎在每块数据到达时
/// 更新的 `task.downloaded_size / speed`（见 `backend/src/downloader/engine.rs` 分片进度回调），
/// 而 `download_file` 本来就持有那个 `Arc<Mutex<DownloadTask>>`；这里只是再拿一份克隆去读它，
/// **不改核心、不复制业务逻辑**，也避免动到与 server 共用的引擎签名。
#[uniffi::export(callback_interface)]
pub trait DownloadProgress: Send + Sync {
    /// `downloaded` / `total` 为字节；`speed_bps` 为瞬时速度（字节/秒）。
    fn on_progress(&self, downloaded: i64, total: i64, speed_bps: i64);
}

/// 下载单个文件到本地真实路径（**会落盘**）。
///
/// 直接复用 `DownloadEngine::download` 的「独立下载模式」：内部完成探测链接→淘汰慢链→
/// 并发分片下载→校验文件大小→把 `.downloading` 临时文件 rename 成 `local_path`。
/// 引擎结构体不持事件发送器（WS 事件在 DownloadManager 层），故可独立驱动，不把 server 拖进来。
///
/// **落盘位置必须是真实文件系统路径**（引擎用 tokio::fs 写，写不了 `content://` SAF URI）：
/// Kotlin 侧传 App 私有外部目录（`getExternalFilesDir`）下的完整文件路径，或（官方直写模式）
/// 由 SAF Tree URI 还原出的真实绝对路径。
///
/// `total_size`/`fs_id` 由 list_files 的条目带过来；`total_size` 用于分片切算与完成后的大小校验。
/// `progress`：下载期间约每 500ms 回调一次实时进度，收尾再补报一次终态；回调发生在核心工作线程，
/// Kotlin 侧若用于刷 UI 须自行切主线程。阻塞调用，整文件下完才返回，须在 IO 线程调。
///
/// `resume`/`resume_id`/`wal_dir`：**断点续传开关（opt-in，关时与历史行为逐字节等价）**。
/// `resume=false` 或 `resume_id`/`wal_dir` 为空 → 传 `None`，独立模式不碰 WAL/元数据（每次从头下）。
/// `resume=true` → 用 `wal_dir` 目录下的 `{resume_id}.meta`/`.wal` 复用核心现成分片持久化原语，
/// 跨进程重启续传未完成分片。`wal_dir` 须为 App 私有、跨重启存活的绝对路径目录。
///
/// `control`：暂停/取消句柄（下载引擎无暂停位，`pause()`/`cancel()` 均触发 `stop` 令牌中断引擎）。
/// 中断后本函数返回 [CoreError::Cancelled]（仅当任务未到 Completed 终态），已下分片保留在
/// `.downloading` + WAL；暂停→继续 = 重新调本函数（resume=true + 同 resume_id/wal_dir）。
#[uniffi::export]
pub fn download_file(
    cred: Credentials,
    remote_path: String,
    local_path: String,
    total_size: i64,
    fs_id: i64,
    resume: bool,
    resume_id: String,
    wal_dir: String,
    control: Arc<TransferControl>,
    progress: Box<dyn DownloadProgress>,
) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    // 取链内部走 Locate 签名，uid 参与 SHA1；为 0 时引擎会在取链阶段 bail，这里提前给明确文案
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，无法生成 Locate 签名，请重新登录".into(),
        });
    }
    if local_path.is_empty() {
        return Err(CoreError::Internal {
            detail: "本地保存路径为空".into(),
        });
    }
    let engine = DownloadEngine::new(user);
    // 🔥 断点续传：仅在开关打开且身份/目录齐备时启用，否则 None（关开关路径与今日等价）
    let task = Arc::new(Mutex::new(DownloadTask::new(
        fs_id.max(0) as u64,
        remote_path,
        PathBuf::from(&local_path),
        total_size.max(0) as u64,
        Uid(cred.uid.max(0) as u64),
    )));
    let semaphore = Arc::new(Semaphore::new(DOWNLOAD_MAX_PARALLEL));
    // 下载引擎无暂停位：pause()/cancel() 均触发 stop 令牌中断引擎（已下分片保留在 WAL）
    let cancellation_token = control.stop_token();
    // Box → Arc，让轮询协程与收尾回调共用同一份监听器（trait: Send+Sync，故 Arc 亦 Send+Sync）
    let progress: Arc<dyn DownloadProgress> = Arc::from(progress);

    let result = runtime().block_on(async {
        // 进度轮询：与引擎并发跑在同一个多线程 runtime 上，约每 500ms 读一次共享任务态。
        // 引擎把任务标成 Completed/Failed 终态后本协程自行收束。
        let poll_task = task.clone();
        let poll_progress = progress.clone();
        let poller = tokio::spawn(async move {
            loop {
                let (downloaded, total, speed, finished) = {
                    let t = poll_task.lock().await;
                    let finished = matches!(t.status, TaskStatus::Completed | TaskStatus::Failed);
                    (t.downloaded_size, t.total_size, t.speed, finished)
                };
                poll_progress.on_progress(downloaded as i64, total as i64, speed as i64);
                if finished {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(500)).await;
            }
        });

        let r = engine.download(task.clone(), semaphore, cancellation_token).await;

        // 收尾：停轮询，并以任务终态补报一次，保证 UI 一定拿到 100%（成功）或末值（失败）
        poller.abort();
        let (downloaded, total, completed) = {
            let t = task.lock().await;
            (
                t.downloaded_size,
                t.total_size,
                matches!(t.status, TaskStatus::Completed),
            )
        };
        progress.on_progress(downloaded as i64, total as i64, 0);
        (r, completed)
    });
    let (r, completed) = result;
    // 引擎在「启动前/取链后被取消」也回 Ok，故用 completed 区分真成功与中止：
    //   - 未到 Completed 且 stop 已触发 → Cancelled（Kotlin 按意图置 PAUSED/CANCEL）；
    //   - 已到 Completed → 成功（取消竞态发生在完成之后，照常返回 Ok）。
    match r {
        Ok(()) if completed => Ok(()),
        Ok(()) if control.is_cancelled() || control.is_paused() => Err(CoreError::Cancelled {
            detail: "下载已中止".into(),
        }),
        Ok(()) => Ok(()),
        Err(e) => {
            if control.is_cancelled() || control.is_paused() {
                Err(CoreError::Cancelled {
                    detail: "下载已中止".into(),
                })
            } else {
                Err(to_core_error(e))
            }
        }
    }
}

/// 上传进度回调：由 Kotlin 侧实现，核心在 [upload_file] 期间约每 500ms 读一次共享任务态后回调。
///
/// 与 [DownloadProgress] 同构：进度真源是引擎每片成功后更新的 `task.uploaded_size / speed`
/// （见 `backend/src/uploader/engine.rs`），而 `upload_file` 本就持有那份 `Arc<Mutex<UploadTask>>`，
/// 这里只是再克隆一份去读，**不改核心引擎、不复制业务逻辑**。
#[uniffi::export(callback_interface)]
pub trait UploadProgress: Send + Sync {
    /// `uploaded` / `total` 为字节；`speed_bps` 为瞬时速度（字节/秒）。
    fn on_progress(&self, uploaded: i64, total: i64, speed_bps: i64);
}

/// 上传单个本地**真实路径**文件到网盘（会写到远端）。
///
/// 复用核心 `UploadEngine` 的独立上传流程：block_list 计算→precreate（可能秒传）→并发分片上传→create_file 合并；
/// 与下载对称，可脱离 `UploadManager` 直接构造引擎，不把 server/多账号调度拖进来。
///
/// **`local_path` 必须是真实文件系统路径**（引擎用 `std::fs::File::open` 读分片，读不了 `content://` SAF URI）：
/// Kotlin 侧先用 ContentResolver 把 SAF 选中的文件拷进 App 私有目录（`getExternalFilesDir`），再把该真实路径传进来。
///
/// - `total_size` 为本地文件字节数（分片切算与 createfile 用）；
/// - `vip_type`：0=普通/1=会员/2=超级会员，决定分片尺寸（`with_vip_type`），并发分片数由引擎按文件大小自适应；
/// - `overwrite`：true→覆盖同名（rtype=3），false→自动重命名（rtype=1，百度侧生成 `名(1).ext`）；
/// - `progress`：上传期间约每 500ms 回调实时进度，收尾补报一次终态；回调在核心工作线程，Kotlin 刷 UI 须切主线程。
///   阻塞调用，整文件传完才返回，须在 IO 线程调。
///
/// `control`：暂停/取消句柄。暂停走引擎保活模态（`paused` 位挂起派发、uploadid/分片态驻内存，
/// `resume()` 即续）；取消触发 `cancel` 令牌中止引擎，本函数返回 [CoreError::Cancelled]。
///
/// `resume`/`resume_id`/`resume_dir`：**跨进程断点续传（opt-in）**。只要 `resume_id`/`resume_dir`
/// 非空，上传期间就把「uploadid + 已完成分片索引 + 布局校验字段」持续落盘为
/// `{resume_dir}/{resume_id}.upload.json`（App 随时被杀都有断点可续）；
/// `resume=true` 时读会话校验布局（remote/大小/vip/分片数/staging 文件全一致），
/// 一致则重算 block_list、播种已完成分片、复用 uploadid 续传，不一致静默退回从头重传。
/// 成功/取消都会删会话文件（无游离不变式）；失败保留会话供「继续」。阻塞调用，须在 IO 线程调。
#[uniffi::export]
pub fn upload_file(
    cred: Credentials,
    local_path: String,
    remote_path: String,
    total_size: i64,
    vip_type: i32,
    overwrite: bool,
    resume: bool,
    resume_id: String,
    resume_dir: String,
    control: Arc<TransferControl>,
    progress: Box<dyn UploadProgress>,
) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，请先完成登录".into(),
        });
    }
    if local_path.is_empty() {
        return Err(CoreError::Internal {
            detail: "本地文件路径为空".into(),
        });
    }
    let size = total_size.max(0) as u64;
    let vip = VipType::from_u32(vip_type.max(0) as u32);
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let task = Arc::new(Mutex::new(UploadTask::new(
        PathBuf::from(&local_path),
        remote_path.clone(),
        size,
    )));
    let cm_init = UploadChunkManager::with_vip_type(size, vip);
    let chunk_count = cm_init.chunk_count();
    let chunk_manager = Arc::new(Mutex::new(cm_init));
    let server_health = Arc::new(PcsServerHealthManager::from_servers(vec![
        "d.pcs.baidu.com".to_string(),
        "c.pcs.baidu.com".to_string(),
        "pcs.baidu.com".to_string(),
    ]));
    let sess_path = session_path(&resume_dir, &resume_id);

    // 🔥 续传装载：会话存在且布局全一致才复用 uploadid；任一不符静默退回普通上传
    // （staging 文件被替换/重算分片算法变过，旧断点均不可信，宁重传不串块）
    let mut resume_pair: Option<(String, String)> = None;
    let mut seed_completed: Vec<usize> = Vec::new();
    if resume {
        if let Some(path) = sess_path.as_ref() {
            if let Some(sess) = load_upload_session(path) {
                let staging_ok = std::fs::metadata(&local_path)
                    .map(|m| m.len() == sess.total_size)
                    .unwrap_or(false);
                if sess.remote_path == remote_path
                    && sess.total_size == size
                    && sess.vip_type == vip as u32
                    && sess.chunk_count == chunk_count
                    && staging_ok
                {
                    // 确定性重算：同一 staging 文件 + 同一 vip → 与首传完全一致的 block_list
                    let block_list = runtime()
                        .block_on(RapidUploadChecker::calculate_block_list(
                        &PathBuf::from(&local_path),
                        vip,
                    ))
                        .map_err(to_core_error)?;
                    seed_completed = sess.completed;
                    resume_pair = Some((sess.upload_id, block_list));
                }
            }
        }
    }

    // 上传引擎只拿硬取消令牌：暂停走可逆的 paused 位（引擎保活），取消才中止整个上传
    let mut engine = UploadEngine::new(
        client,
        task.clone(),
        chunk_manager.clone(),
        server_health,
        control.cancel_token(),
        vip,
    )
    .with_pause_flag(control.pause_flag());
    if let Some((id, bl)) = resume_pair {
        engine = engine.with_resume(id, bl);
    }
    // Box → Arc，让轮询协程与收尾回调共用同一份监听器（trait: Send+Sync，故 Arc 亦 Send+Sync）
    let progress: Arc<dyn UploadProgress> = Arc::from(progress);

    let result = runtime().block_on(async {
        // 冲突策略在此设（UploadTask::new 默认 SmartDedup，按用户选择改）：覆盖=rtype3 / 重命名=rtype1
        {
            let mut t = task.lock().await;
            t.conflict_strategy = if overwrite {
                UploadConflictStrategy::Overwrite
            } else {
                UploadConflictStrategy::AutoRename
            };
        }
        // 续传播种：会话里的已完成分片直接标完成（md5 不必——createfile 用的是重算的 block_list）
        if !seed_completed.is_empty() {
            let mut cm = chunk_manager.lock().await;
            for idx in seed_completed.iter().filter(|i| **i < chunk_count) {
                cm.mark_completed(*idx, None);
            }
        }

        // 进度轮询：与引擎并发跑在同一 runtime，约每 500ms 读一次共享任务态，引擎标终态后自束。
        // 顺带把续传会话落盘（App 被杀也能续）：拿到 uploadid 后、完成分片有变化时才写。
        let poll_task = task.clone();
        let poll_progress = progress.clone();
        let poll_chunks = chunk_manager.clone();
        let poll_sess = sess_path.clone();
        let sess_meta = UploadSession {
            upload_id: String::new(),
            remote_path: remote_path.clone(),
            total_size: size,
            vip_type: vip as u32,
            chunk_count,
            completed: Vec::new(),
        };
        let poller = tokio::spawn(async move {
            let mut last_completed: Option<usize> = None;
            loop {
                let (uploaded, total, speed, finished, upload_id) = {
                    let t = poll_task.lock().await;
                    let finished = matches!(
                        t.status,
                        UploadTaskStatus::Completed
                            | UploadTaskStatus::Failed
                            | UploadTaskStatus::RapidUploadSuccess
                    );
                    (
                        t.uploaded_size,
                        t.total_size,
                        t.speed,
                        finished,
                        t.upload_id.clone(),
                    )
                };
                poll_progress.on_progress(uploaded as i64, total as i64, speed as i64);
                if let (Some(path), Some(id)) = (&poll_sess, upload_id) {
                    let (done_n, completed) = {
                        let cm = poll_chunks.lock().await;
                        (
                            cm.completed_count(),
                            cm.chunks()
                                .iter()
                                .filter(|c| c.completed)
                                .map(|c| c.index)
                                .collect::<Vec<_>>(),
                        )
                    };
                    if last_completed != Some(done_n) {
                        let mut sess = sess_meta.clone();
                        sess.upload_id = id;
                        sess.completed = completed;
                        if write_upload_session(path, &sess).await {
                            last_completed = Some(done_n);
                        }
                    }
                }
                if finished {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(500)).await;
            }
        });

        let r = engine.upload().await;

        // 收尾：停轮询，以任务态补报一次（秒传时引擎不回写 uploaded_size，终态由 Service 的 SUCCESS 收尾兑正）
        poller.abort();
        let (uploaded, total) = {
            let t = task.lock().await;
            (t.uploaded_size, t.total_size)
        };
        progress.on_progress(uploaded as i64, total as i64, 0);
        r
    });

    // 会话文件生命周期（无游离不变式）：成功/取消都删；真失败保留供「继续」。
    // 暂停不会走到这里——引擎保活、本调用仍在 block_on 里等 resume()/cancel()。
    match result {
        Ok(()) => {
            delete_upload_session(sess_path.as_ref());
            Ok(())
        }
        Err(e) if control.is_cancelled() => {
            delete_upload_session(sess_path.as_ref());
            drop(e);
            Err(CoreError::Cancelled {
                detail: "上传已中止".into(),
            })
        }
        Err(e) => Err(to_core_error(e)),
    }
}

/// 上传续传会话（`{resume_dir}/{resume_id}.upload.json` 的落盘结构）。
///
/// **为什么需要**：核心 `UploadEngine` 的 uploadid/分片完成态只活在内存，App 被杀即丢；
/// 而百度 app 式体验要求「今天暂停明天继续」。本快照把续传所需的最小事实落盘：
/// 已取得的 uploadid + 已完成分片索引 + 布局校验字段（remote/大小/vip/分片数）。
/// 布局任一不符或 staging 文件尺寸对不上 → 会话作废，退回从头重传。
#[derive(Clone, serde::Serialize, serde::Deserialize)]
struct UploadSession {
    upload_id: String,
    remote_path: String,
    total_size: u64,
    vip_type: u32,
    chunk_count: usize,
    completed: Vec<usize>,
}

fn session_path(resume_dir: &str, resume_id: &str) -> Option<PathBuf> {
    if resume_dir.is_empty() || resume_id.is_empty() {
        None
    } else {
        Some(PathBuf::from(resume_dir).join(format!("{resume_id}.upload.json")))
    }
}

fn load_upload_session(path: &Path) -> Option<UploadSession> {
    let data = std::fs::read(path).ok()?;
    serde_json::from_slice(&data).ok()
}

/// 原子写会话：先写 `.tmp` 再 rename，避免进程恰在落盘巾被杀留下半截 JSON
async fn write_upload_session(path: &Path, sess: &UploadSession) -> bool {
    let tmp = PathBuf::from(format!("{}.tmp", path.display()));
    match serde_json::to_vec(sess) {
        Ok(json) => {
            if tokio::fs::write(&tmp, &json).await.is_err() {
                return false;
            }
            tokio::fs::rename(&tmp, path).await.is_ok()
        }
        Err(_) => false,
    }
}

fn delete_upload_session(path: Option<&PathBuf>) {
    if let Some(p) = path {
        let _ = std::fs::remove_file(p);
    }
}

/// 在网盘创建目录（新建文件夹）。
///
/// `remote_path` 为要创建的目录绝对路径（如 `/验证图片`）；父目录须已存在。
///
/// 建目录走 web 端 `/api/create`，与下载/上传只靠 BDUSS cookie 不同，**必须先有 bdstoken**；
/// 而独立构造的 `NetdiskClient` 未随登录预热，故这里先 `warmup_and_get_cookies()`（借 ptoken
/// 走一次网页预热取回 bdstoken 并缓存进 client），再调 `create_folder`。预热是一次额外网络往返，
/// 仅在用户点「新建目录」时触发，不在列表/上传热路径上。阻塞调用，须在 IO 线程调。
#[uniffi::export]
pub fn create_folder(cred: Credentials, remote_path: String) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，请先完成登录".into(),
        });
    }
    if remote_path.is_empty() {
        return Err(CoreError::Internal {
            detail: "目录路径为空".into(),
        });
    }
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    runtime()
        .block_on(async {
            // bdstoken 由预热补齐（web API 建目录必需，否则 create_folder 直接 bail）
            client.warmup_and_get_cookies().await.map_err(to_core_error)?;
            client.create_folder(&remote_path).await.map(|_| ())
        })
        .map_err(to_core_error)
}

/// 删除网盘文件或目录（一个接口同时管文件与目录）。
///
/// `paths` 为待删的网盘绝对路径列表（文件的 `path` 或目录的 `path`）。删除走 web 端
/// `/api/filemanager?opera=delete`，与建目录一样**必须先有 bdstoken**，故先 `warmup_and_get_cookies()`
/// 借 ptoken 预热补齐。目录会**递归删除其内部全部内容**（`delete_files_chunked` 内部对大目录
/// 分块删、规避 errno=132 二次验证）。百度侧删除会进入回收站，可从回收站页恢复。
/// 阻塞网络调用，须在 IO 线程调。部分失败（非全部成功）以 `ApiError` 带 `error` 文案报出。
#[uniffi::export]
pub fn delete_files(cred: Credentials, paths: Vec<String>) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，请先完成登录".into(),
        });
    }
    if paths.is_empty() {
        return Err(CoreError::Internal {
            detail: "未选择要删除的路径".into(),
        });
    }
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let resp = runtime()
        .block_on(async {
            // bdstoken 由预热补齐（web API 删除必需）；chunked 变体额外处理大目录递归与风控分块
            client.warmup_and_get_cookies().await.map_err(to_core_error)?;
            client.delete_files_chunked(&paths).await
        })
        .map_err(to_core_error)?;
    if resp.success {
        Ok(())
    } else {
        Err(CoreError::ApiError {
            detail: resp
                .error
                .unwrap_or_else(|| format!("删除失败 errno={}", resp.errno.unwrap_or(-1))),
        })
    }
}

// ==================== 文件管理操作（重命名 / 移动 / 复制） ====================

/// OnDup 的 i32 编码转回核心枚举：0=不给（用百度默认 fail），1=newcopy，2=overwrite。
fn ondup_from_i32(v: i32) -> Option<OnDup> {
    match v {
        1 => Some(OnDup::Newcopy),
        2 => Some(OnDup::Overwrite),
        _ => None,
    }
}

/// 把后端 `FileOperationOutcome` 简化成 FFI 结果：成功 `Ok(())`，失败抛 `ApiError`（带用户可读 message）。
///
/// 失败 message 空时（少见）回退到 errno/task_errno，保证文案对用户有意义。
fn file_op_ok(outcome: FileOperationOutcome, what: &str) -> Result<(), CoreError> {
    match outcome {
        FileOperationOutcome::Success(_) => Ok(()),
        FileOperationOutcome::Failed { message, payload } => Err(CoreError::ApiError {
            detail: if message.is_empty() {
                format!(
                    "{what}失败 errno={}",
                    payload.errno.or(payload.task_errno).unwrap_or(-1)
                )
            } else {
                message
            },
        }),
    }
}

/// 重命名网盘单个文件/目录（filemanager opera=rename）。
///
/// `path` 为源绝对路径，`fs_id` 为其 fs_id（rename 协议要带数字 id），`new_name` 为新名（不含路径分隔）。
/// 文件名合法性**复用后端 `validate_filename`**（与 Web 前端同源规则），不合法直接以 `Internal` 报出、不发请求。
/// rename 走 web API 需 bdstoken，与删除/建目录一样先 `warmup_and_get_cookies()`。阻塞网络调用，须在 IO 线程调。
#[uniffi::export]
pub fn file_rename(
    cred: Credentials,
    path: String,
    fs_id: i64,
    new_name: String,
) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，请先完成登录".into(),
        });
    }
    if let Err(msg) = validate_filename(&new_name) {
        return Err(CoreError::Internal { detail: msg });
    }
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    runtime().block_on(async {
        client.warmup_and_get_cookies().await.map_err(to_core_error)?;
        let item = RenameItem {
            path,
            newname: new_name,
            id: fs_id.max(0) as u64,
        };
        let outcome = client.rename_file(item).await.map_err(to_core_error)?;
        file_op_ok(outcome, "重命名")
    })
}

/// 移动 / 复制单个网盘文件或目录到 `dest_dir`（filemanager opera=move/copy，二者只差一步）。
///
/// `path` 源绝对路径；`dest_dir` 目标父目录（绝对、无尾斜杠，根为 `/`）；`new_name` 目标名（同名=原样搬，
/// 异名=搬过去并改名）；`ondup` 目标已有同名时的策略（见 [ondup_from_i32]）。复用后端单条 item 也走批量接口
/// （`&[_]`），零复制业务逻辑。同样先预热取 bdstoken。阻塞网络调用，须在 IO 线程调。
fn file_move_or_copy(
    cred: Credentials,
    path: String,
    dest_dir: String,
    new_name: String,
    ondup: i32,
    copy: bool,
) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，请先完成登录".into(),
        });
    }
    if !dest_dir.starts_with('/') {
        return Err(CoreError::Internal {
            detail: "目标目录非法（须以 / 开头）".into(),
        });
    }
    if let Err(msg) = validate_filename(&new_name) {
        return Err(CoreError::Internal { detail: msg });
    }
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    // 目标父目录去尾斜杠（根 "/" 保留）；百度 dest 约定不带尾斜杠
    let dest = if dest_dir.len() > 1 { dest_dir.trim_end_matches('/').to_string() } else { dest_dir };
    let item = FileOperationItem {
        path,
        dest,
        newname: new_name,
    };
    let od = ondup_from_i32(ondup);
    let what = if copy { "复制" } else { "移动" };
    runtime().block_on(async {
        client.warmup_and_get_cookies().await.map_err(to_core_error)?;
        let outcome = if copy {
            client.copy_files(&[item], od).await.map_err(to_core_error)?
        } else {
            client.move_files(&[item], od).await.map_err(to_core_error)?
        };
        file_op_ok(outcome, what)
    })
}

#[uniffi::export]
pub fn file_move(
    cred: Credentials,
    path: String,
    dest_dir: String,
    new_name: String,
    ondup: i32,
) -> Result<(), CoreError> {
    file_move_or_copy(cred, path, dest_dir, new_name, ondup, false)
}

#[uniffi::export]
pub fn file_copy(
    cred: Credentials,
    path: String,
    dest_dir: String,
    new_name: String,
    ondup: i32,
) -> Result<(), CoreError> {
    file_move_or_copy(cred, path, dest_dir, new_name, ondup, true)
}

/// 批量移动 / 复制多个网盘项到同一 `dest_dir`（保留各自原名）。
///
/// 后端 `move_files/copy_files(&[_], ondup)` 本就接受批量条目，这里一次请求搬多项、
/// **只预热一次**取 bdstoken（单条 `file_move` 每条都要重建 client + 预热，项数一多就退化成 N 次网络往返，
/// 故单独开批量入口而非在 Kotlin 侧循环）。`paths` 为源绝对路径列表；目标名取各路径最后一段（保名，
/// 已存在的网盘名无需再走 `validate_filename`）。`ondup` 同 [ondup_from_i32]。uid 缺失拒；目标须以 / 开头。
/// 阻塞网络调用，须在 IO 线程调。
fn file_move_or_copy_batch(
    cred: Credentials,
    paths: Vec<String>,
    dest_dir: String,
    ondup: i32,
    copy: bool,
) -> Result<(), CoreError> {
    let user = build_user_auth(&cred)?;
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，请先完成登录".into(),
        });
    }
    if paths.is_empty() {
        return Err(CoreError::Internal {
            detail: "未选择要操作的路径".into(),
        });
    }
    if !dest_dir.starts_with('/') {
        return Err(CoreError::Internal {
            detail: "目标目录非法（须以 / 开头）".into(),
        });
    }
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    // 目标父目录去尾斜杠（根 "/" 保留）；百度 dest 约定不带尾斜杠
    let dest = if dest_dir.len() > 1 {
        dest_dir.trim_end_matches('/').to_string()
    } else {
        dest_dir
    };
    let items: Vec<FileOperationItem> = paths
        .into_iter()
        .map(|path| {
            let newname = path.rsplit('/').next().unwrap_or("").to_string();
            FileOperationItem {
                path,
                dest: dest.clone(),
                newname,
            }
        })
        .collect();
    let od = ondup_from_i32(ondup);
    let what = if copy { "复制" } else { "移动" };
    runtime().block_on(async {
        client.warmup_and_get_cookies().await.map_err(to_core_error)?;
        let outcome = if copy {
            client.copy_files(&items, od).await.map_err(to_core_error)?
        } else {
            client.move_files(&items, od).await.map_err(to_core_error)?
        };
        file_op_ok(outcome, what)
    })
}

#[uniffi::export]
pub fn file_move_batch(
    cred: Credentials,
    paths: Vec<String>,
    dest_dir: String,
    ondup: i32,
) -> Result<(), CoreError> {
    file_move_or_copy_batch(cred, paths, dest_dir, ondup, false)
}

#[uniffi::export]
pub fn file_copy_batch(
    cred: Credentials,
    paths: Vec<String>,
    dest_dir: String,
    ondup: i32,
) -> Result<(), CoreError> {
    file_move_or_copy_batch(cred, paths, dest_dir, ondup, true)
}

/// 生成的分享链接信息（[create_share] 返回）
#[derive(uniffi::Record)]
pub struct ShareInfo {
    /// 分享链接（形如 `https://pan.baidu.com/s/1xxxx`）
    pub link: String,
    /// 提取码（4 位；回传方便 Kotlin 侧展示/复制，与传入的 pwd 一致）
    pub pwd: String,
}

/// 为网盘文件/目录生成分享链接（可一次分享多个路径）。
///
/// **零改后端**：复用 `NetdiskClient::share_set`（`pan.baidu.com/share/pset`，仅 BDUSS 鉴权、
/// 无需 bdstoken/预热，与 [list_files]/[search_files] 同一条鉴权路径，故不 ensureUid）。
///
/// - `paths`：要分享的绝对路径（文件/目录皆可，可多选）；空则报错。
/// - `period`：有效期天数，仅接受 0(永久)/1/7/30（与 Web 端 [create_share handler] 同源约定）。
/// - `pwd`：4 位字母数字提取码。核心不引随机依赖——由 Kotlin 侧生成（留空时）或用户输入后传入。
///
/// 失败时把百度 `ShareSetResponse::error_reason()`（含 -6/-70/108/110/115/9400 等受限文案）原样抛 `ApiError`。
/// 阻塞网络调用，须在 IO 线程调。
#[uniffi::export]
pub fn create_share(
    cred: Credentials,
    paths: Vec<String>,
    period: i32,
    pwd: String,
) -> Result<ShareInfo, CoreError> {
    if paths.is_empty() {
        return Err(CoreError::Internal {
            detail: "分享路径列表不能为空".into(),
        });
    }
    if !matches!(period, 0 | 1 | 7 | 30) {
        return Err(CoreError::Internal {
            detail: "有效期仅支持 0(永久)/1/7/30 天".into(),
        });
    }
    let pwd = pwd.trim().to_string();
    if pwd.len() != 4 || !pwd.chars().all(|c| c.is_ascii_alphanumeric()) {
        return Err(CoreError::Internal {
            detail: "提取码须为 4 位字母或数字".into(),
        });
    }
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    runtime().block_on(async {
        let resp = client
            .share_set(&paths, period, &pwd)
            .await
            .map_err(to_core_error)?;
        if resp.is_success() {
            Ok(ShareInfo {
                link: resp.link,
                pwd,
            })
        } else {
            Err(CoreError::ApiError {
                detail: resp.error_reason(),
            })
        }
    })
}

// ==================== 分享管理（我创建的分享：列表 / 取消 / 取提取码） ====================

/// 一条分享记录摘要（[share_list_shares] 返回，对齐 `netdisk::ShareRecord`、裁剪到列表展示所需）
#[derive(uniffi::Record)]
pub struct ShareSummary {
    pub share_id: i64,
    /// 分享代表项的网盘文件 ID，用于在目录列表中按身份定位，避免路径格式差异造成漏项。
    pub fs_id: i64,
    pub thumbnail_url: Option<String>,
    /// 从 typical_path 取的文件名
    pub title: String,
    /// 分享的代表路径（typical_path）
    pub path: String,
    /// 完整分享链接（来自 shortlink）
    pub link: String,
    pub view_count: i32,
    /// 0=正常 1=已失效 3=审核中（百度 status）
    pub status: i32,
    /// -1=已过期 0=有期限且未过期 1=永久
    pub expired_type: i32,
    /// 过期时间点 Unix 秒；0=永久或已过期（复用 `ShareRecord::expire_at(now)`）
    pub expire_at: i64,
}

/// [share_list_shares] 返回：当页分享 + 总数（百度按页固定页大小、回 total）
#[derive(uniffi::Record)]
pub struct SharePage {
    pub shares: Vec<ShareSummary>,
    pub total: i32,
}

/// [share_detail] 返回：单条分享的提取码（pwd，空串=无密码）与短链
#[derive(uniffi::Record)]
pub struct ShareDetail {
    pub pwd: String,
    pub shorturl: String,
}

/// 当前 Unix 秒（用 std::time 算、不给 core-android 引 chrono）
fn now_epoch_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// 列出我创建的分享（分页，`page` 从 1 起）。复用 `NetdiskClient::share_list`（`GET /share/record`，
/// **仅 BDUSS 鉴权、无需 bdstoken/预热**，与 [list_files]/[create_share] 同一条鉴权路径，故不 ensureUid）。
#[uniffi::export]
pub fn share_list_shares(cred: Credentials, page: i32) -> Result<SharePage, CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let resp = runtime()
        .block_on(async { client.share_list(page.max(1) as u32).await })
        .map_err(to_core_error)?;
    if !resp.is_success() {
        return Err(CoreError::ApiError {
            detail: if resp.errmsg.is_empty() {
                format!("获取分享列表失败 errno={}", resp.errno)
            } else {
                resp.errmsg
            },
        });
    }
    // typicalPath 是列表接口给的代表路径，文件移动/改名后可能已经过期。
    // 分享记录还带 fsIds，用当前 fs_id 元信息覆盖旧路径，保证点击后能定位到现位置。
    let fs_ids: Vec<u64> = resp
        .list
        .iter()
        .flat_map(|record| record.fs_ids.iter().copied())
        .filter(|id| *id > 0)
        .map(|id| id as u64)
        .collect();
    let mut current_files: std::collections::HashMap<u64, (String, Option<String>)> = runtime()
        .block_on(async { client.filemetas_by_fs_ids(&fs_ids).await })
        .map(|meta| {
            meta.list
                .into_iter()
                .map(|item| {
                    let thumbnail_url = item
                        .thumbs
                        .and_then(baidu_netdisk_rust::netdisk::FileThumbs::preferred_url);
                    (item.fs_id, (item.path, thumbnail_url))
                })
                .collect()
        })
        .unwrap_or_default();

    // 按 fs_id 调用 multimedia/filemetas 在部分账号会返回 errno=9019 need verify。
    // 回退到已验证正常的 xpan/file?method=list&web=1：用 share/record 给出的 typicalPath
    // 列出父目录并精确匹配文件，复用 FileItem.thumbs；如果 filemetas 已给当前路径则保留该路径。
    let mut fallback_paths = Vec::new();
    let mut seen_paths = std::collections::HashSet::new();
    for record in &resp.list {
        let needs_fallback = record.fs_ids.iter().any(|id| {
            u64::try_from(*id)
                .ok()
                .and_then(|fs_id| current_files.get(&fs_id))
                .is_none_or(|(_, thumbnail_url)| thumbnail_url.is_none())
        });
        if needs_fallback
            && !record.typical_path.is_empty()
            && seen_paths.insert(record.typical_path.clone())
        {
            fallback_paths.push(record.typical_path.clone());
        }
    }
    if !fallback_paths.is_empty() {
        if let Ok(fallback) = runtime().block_on(async { client.filemetas(&fallback_paths).await }) {
            for item in fallback.list {
                let thumbnail_url = item
                    .thumbs
                    .and_then(baidu_netdisk_rust::netdisk::FileThumbs::preferred_url);
                current_files
                    .entry(item.fs_id)
                    .and_modify(|(current_path, current_thumbnail)| {
                        if current_path.is_empty() {
                            *current_path = item.path.clone();
                        }
                        if current_thumbnail.is_none() {
                            *current_thumbnail = thumbnail_url.clone();
                        }
                    })
                    .or_insert((item.path, thumbnail_url));
            }
        }
    }

    let now = now_epoch_secs();
    let shares = resp
        .list
        .into_iter()
        .map(|r| {
            // 先做只读计算（filename/expire_at 借 &r），再搬字段，避免部分移动后不能再借
            let current_item = r
                .fs_ids
                .iter()
                .filter_map(|id| u64::try_from(*id).ok())
                .find_map(|id| current_files.get(&id).cloned().map(|(path, thumb)| (id, path, thumb)));
            let (fs_id, path, thumbnail_url) = current_item
                .map(|(id, path, thumb)| (id as i64, path, thumb))
                .unwrap_or_else(|| (r.fs_ids.first().copied().unwrap_or_default(), r.typical_path.clone(), None));
            let title = path.rsplit('/').next().unwrap_or(&path).to_string();
            let expire_at = r.expire_at(now);
            let expired_type = r.expired_type;
            ShareSummary {
                share_id: r.share_id as i64,
                fs_id,
                thumbnail_url,
                title,
                path,
                link: r.shortlink,
                view_count: r.view_count,
                status: r.status,
                expired_type,
                expire_at,
            }
        })
        .collect();
    Ok(SharePage {
        shares,
        total: resp.total as i32,
    })
}

/// 取消一个或多个分享（[share_ids] 为 ShareSummary.share_id）。复用 `NetdiskClient::share_cancel`
/// （`POST /share/cancel`，仅 BDUSS）。share_id 非正数直接拒；失败透出百度 errno/errmsg。
#[uniffi::export]
pub fn share_cancel_shares(cred: Credentials, share_ids: Vec<i64>) -> Result<(), CoreError> {
    if share_ids.is_empty() {
        return Err(CoreError::Internal {
            detail: "分享 ID 列表不能为空".into(),
        });
    }
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let ids: Vec<u64> = share_ids.iter().map(|&x| x.max(0) as u64).collect();
    let resp = runtime()
        .block_on(async { client.share_cancel(&ids).await })
        .map_err(to_core_error)?;
    if resp.is_success() {
        Ok(())
    } else {
        Err(CoreError::ApiError {
            detail: if resp.errmsg.is_empty() {
                format!("取消分享失败 errno={}", resp.errno)
            } else {
                resp.errmsg
            },
        })
    }
}

/// 取单条分享的提取码（[share_id]）。复用 `NetdiskClient::share_surl_info`（`GET /share/surlinfoinrecord`，
/// sign 由核心 `share_surl_info_sign` 生成、仅 BDUSS）；pwd="0" 已在核心内部转为空串。
#[uniffi::export]
pub fn share_detail(cred: Credentials, share_id: i64) -> Result<ShareDetail, CoreError> {
    if share_id <= 0 {
        return Err(CoreError::Internal {
            detail: "分享 ID 非法".into(),
        });
    }
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let resp = runtime()
        .block_on(async { client.share_surl_info(share_id as u64).await })
        .map_err(to_core_error)?;
    if resp.is_success() {
        Ok(ShareDetail {
            pwd: resp.pwd,
            shorturl: resp.shorturl,
        })
    } else {
        Err(CoreError::ApiError {
            detail: if resp.errmsg.is_empty() {
                format!("获取分享详情失败 errno={}", resp.errno)
            } else {
                resp.errmsg
            },
        })
    }
}

// ==================== 转存（分享预览 / 浏览 / 转存到自己网盘） ====================

/// 分享内的一条文件/目录项（对齐 `transfer::SharedFileInfo`，字段裁剪到列表 + 选择所需）
#[derive(uniffi::Record)]
pub struct ShareEntry {
    pub fs_id: i64,
    pub is_dir: bool,
    /// 分享内绝对路径（转存按 fs_id，浏览子目录按 path）
    pub path: String,
    pub size: i64,
    pub name: String,
}

/// 分享上下文：预览拿到后由 Kotlin 侧持有，回传给「浏览子目录 / 转存」复用，避免重复访问分享页。
///
/// 全字符串、无生命周期，故用无状态 record 而非 UniFFI Object（与 [TransferControl] 需保活不同，
/// 这里每次调用独立建 `NetdiskClient`，靠回传字段还原 `SharePageInfo`，同 `manager::preview_share_dir` 的做法）。
#[derive(uniffi::Record)]
pub struct ShareContext {
    pub short_key: String,
    pub shareid: String,
    pub uk: String,
    /// 分享者 UK（可能与 uk 不同）：个人版转存接口用它，必须原样保留
    pub share_uk: String,
    pub bdstoken: String,
    /// 0=个人版 1=企业版 apaas（决定后续走哪套接口，透传给策略层）
    pub kind: i32,
    /// 提取码校验凭据（个人版 randsk / 企业版 spwd），无提取码时为空串
    pub token: String,
}

/// `share_preview` 返回：分享上下文 + 根目录文件列表
#[derive(uniffi::Record)]
pub struct SharePreview {
    pub context: ShareContext,
    pub files: Vec<ShareEntry>,
    /// 分享根绝对路径（来自响应，可能为空；仅用于展示/推导，转存不依赖）
    pub share_root_path: Option<String>,
}

/// `share_transfer` 返回：转存结果（成功标志 + 转存后新路径/fs_id，供可选下载与跳转定位）
#[derive(uniffi::Record)]
pub struct TransferOutcome {
    pub success: bool,
    /// 转存后在自己网盘里的绝对路径（百度可能改名避免重名）
    pub transferred_paths: Vec<String>,
    /// 转存后新的 fs_id（与 transferred_paths 对应）
    pub transferred_fs_ids: Vec<i64>,
    /// 转存前的分享内原始路径（与 transferred_paths 一一对应）：供 Kotlin 按原始 path 精确反查
    /// 每个选中项的成品路径，避免仅靠下标对齐（百度无返回顺序强契约）
    pub from_paths: Vec<String>,
    pub error: Option<String>,
}

fn share_kind_from_i32(k: i32) -> ShareKind {
    if k == 1 {
        ShareKind::Apaas
    } else {
        ShareKind::Personal
    }
}

fn share_kind_to_i32(k: ShareKind) -> i32 {
    match k {
        ShareKind::Apaas => 1,
        ShareKind::Personal => 0,
    }
}

/// 由回传的 [ShareContext] 还原 `SharePageInfo`（share_uk 单独保留，供转存接口）
fn build_share_page_info(ctx: &ShareContext) -> SharePageInfo {
    SharePageInfo {
        shareid: ctx.shareid.clone(),
        uk: ctx.uk.clone(),
        share_uk: ctx.share_uk.clone(),
        bdstoken: ctx.bdstoken.clone(),
        kind: share_kind_from_i32(ctx.kind),
        short_key: ctx.short_key.clone(),
    }
}

fn to_share_entry(f: SharedFileInfo) -> ShareEntry {
    ShareEntry {
        fs_id: f.fs_id as i64,
        is_dir: f.is_dir,
        path: f.path,
        size: f.size as i64,
        name: f.name,
    }
}

/// 预览分享链接：解析→访问分享页→（有提取码则校验）→列根目录，一次性返回上下文 + 文件列表。
///
/// **零改后端**：全程复用 `NetdiskClient` 的 `parse_share_link`/`access_share_page_for`/
/// `verify_share_password_for`/`list_share_files_for`（个人版/企业版差异由 `netdisk::share` 策略层内化）。
/// `password` 为空时以链接里 `?pwd=` 带的为准。需提取码但未给时，列目录那步会以百度真实 errno 报出。
/// 阻塞网络调用（多次请求），须在 IO 线程调。
#[uniffi::export]
pub fn share_preview(
    cred: Credentials,
    url: String,
    password: Option<String>,
) -> Result<SharePreview, CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let (info, token, list) = runtime()
        .block_on(async {
            let mut link = client.parse_share_link(&url).map_err(to_core_error)?;
            let pwd = password.or_else(|| link.password.clone());
            link.password = pwd.clone();
            let info = client
                .access_share_page_for(&link, true)
                .await
                .map_err(to_core_error)?;
            let token = match &pwd {
                Some(p) => Some(
                    client
                        .verify_share_password_for(&info, p)
                        .await
                        .map_err(to_core_error)?,
                ),
                None => None,
            };
            let list = client
                .list_share_files_for(&info, 1, 300, token.as_deref())
                .await
                .map_err(to_core_error)?;
            Ok::<_, CoreError>((info, token, list))
        })?;
    // 根列表响应里的 uk/shareid 兜底补全（access_page 偶发正则提取为空，同 manager::preview_share）
    let uk = if !list.uk.is_empty() { list.uk } else { info.uk };
    let shareid = if !list.shareid.is_empty() {
        list.shareid
    } else {
        info.shareid
    };
    // share_uk 兜底：access_page 偶发只填 uk 而 share_uk 为空（同 uk 的兜底窗口），
    // 而转存接口用 share_uk 作 url 的 from=；空 share_uk 会直接转存失败，回退到 uk 更可能命中
    //（apaas 下 access_page 本就 uk==share_uk；个人版空窗期用 uk 也比空串好）。
    let share_uk = if !info.share_uk.is_empty() {
        info.share_uk
    } else {
        uk.clone()
    };
    let context = ShareContext {
        short_key: info.short_key,
        shareid,
        uk,
        share_uk,
        bdstoken: info.bdstoken,
        kind: share_kind_to_i32(info.kind),
        token: token.unwrap_or_default(),
    };
    Ok(SharePreview {
        context,
        files: list.files.into_iter().map(to_share_entry).collect(),
        share_root_path: list.share_root_path,
    })
}

/// 浏览分享内指定子目录：用预览回传的 [ShareContext] 还原分享态，不重新访问分享页。
///
/// 复用 `list_share_files_in_dir_for`；企业版 spwd 不像个人版 randsk 那样存 Cookie，
/// 靠 `ctx.token` 显式带上。`page` 从 1 开始。阻塞网络调用，须在 IO 线程调。
#[uniffi::export]
pub fn share_list_dir(
    cred: Credentials,
    ctx: ShareContext,
    dir: String,
    page: i32,
    num: i32,
) -> Result<Vec<ShareEntry>, CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let info = build_share_page_info(&ctx);
    let token = (!ctx.token.is_empty()).then(|| ctx.token.clone());
    let list = runtime()
        .block_on(async {
            client
                .list_share_files_in_dir_for(&info, &dir, page.max(1) as u32, num.max(1) as u32, token.as_deref())
                .await
        })
        .map_err(to_core_error)?;
    Ok(list.into_iter().map(to_share_entry).collect())
}

/// 分页拉取分享**根目录**列表：用预览回传的 [ShareContext] 还原分享态，不重访分享页。
///
/// 与 [share_list_dir] 的分工：根目录的「下一页」不能用 list_dir（个人版根不是可列的 `dir` 路径、
/// `share_root_path` 常为展示名），必须重走 root 接口（复用 `list_share_files_for`，个人版 root=1、
/// apaas short_key+spwd）。`page` 从 1 开始。阻塞网络调用，须在 IO 线程调。
#[uniffi::export]
pub fn share_list_root(
    cred: Credentials,
    ctx: ShareContext,
    page: i32,
    num: i32,
) -> Result<Vec<ShareEntry>, CoreError> {
    let user = build_user_auth(&cred)?;
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let info = build_share_page_info(&ctx);
    let token = (!ctx.token.is_empty()).then(|| ctx.token.clone());
    let list = runtime()
        .block_on(async {
            client
                .list_share_files_for(&info, page.max(1) as u32, num.max(1) as u32, token.as_deref())
                .await
        })
        .map_err(to_core_error)?;
    Ok(list.files.into_iter().map(to_share_entry).collect())
}

/// 异步转存进度回调（UniFFI callback interface）。
///
/// Rust 轮询 `taskquery` 时每拿到一次 `running` 就以百分比（0-100）回调；
/// Kotlin 侧实现此接口刷 UI。须 `Send + Sync`：回调从 tokio worker 线程发出。
#[uniffi::export(callback_interface)]
pub trait TransferProgress: Send + Sync {
    fn on_progress(&self, percent: u32);
}

/// 把分享中选中的文件/目录转存到自己网盘的 `target_path` 目录。
///
/// 复用 `transfer_share_files_for_with_progress`（一个接口管文件与目录，个人版/企业版内化）。`fs_ids` 为分享内选中项。
/// `progress` 传入时，异步转存会把百度 `taskquery` 的百分比透回（同步转存不触发）。
/// uid 缺失先拒（转存接口要真实登录态）。成功返回转存后的新路径与 fs_id（百度可能改名避免重名）。
/// 阻塞网络调用，须在 IO 线程调。**注意**：本函数只负责转存到网盘，不含「转存后自动下载到本地」——
/// 下载由 Kotlin 侧拿返回的 `transferred_paths`/`transferred_fs_ids` 喂给既有下载链（§5）完成。
#[uniffi::export]
pub fn share_transfer(
    cred: Credentials,
    ctx: ShareContext,
    fs_ids: Vec<i64>,
    target_path: String,
    progress: Option<Box<dyn TransferProgress>>,
) -> Result<TransferOutcome, CoreError> {
    let user = build_user_auth(&cred)?;
    if user.uid == 0 {
        return Err(CoreError::LoginInvalid {
            detail: "缺少 uid，请先完成登录".into(),
        });
    }
    if fs_ids.is_empty() {
        return Err(CoreError::Internal {
            detail: "未选择要转存的文件".into(),
        });
    }
    if target_path.is_empty() {
        return Err(CoreError::Internal {
            detail: "转存目标目录为空".into(),
        });
    }
    let client = NetdiskClient::new(user).map_err(to_core_error)?;
    let info = build_share_page_info(&ctx);
    let token = (!ctx.token.is_empty()).then(|| ctx.token.clone());
    let ids: Vec<u64> = fs_ids.iter().map(|&v| v.max(0) as u64).collect();
    // 把 UniFFI 回调接口包成核心的 Arc 闭包；progress 为 None 时不传（同服务端路径）
    let on_progress: Option<baidu_netdisk_rust::netdisk::share::ProgressCallback> =
        progress.map(|p| Arc::new(move |v: u32| p.on_progress(v)) as _);
    let result = runtime()
        .block_on(async {
            client
                .transfer_share_files_for_with_progress(
                    &info,
                    &ids,
                    &target_path,
                    None,
                    token.as_deref(),
                    on_progress,
                )
                .await
        })
        .map_err(to_core_error)?;
    Ok(TransferOutcome {
        success: result.success,
        transferred_paths: result.transferred_paths,
        transferred_fs_ids: result.transferred_fs_ids.into_iter().map(|v| v as i64).collect(),
        from_paths: result.from_paths,
        error: result.error,
    })
}

// ==================== 扫码登录（第二条登录路，非 WebView） ====================

/// 二维码图（`QrLogin::generate` 返回）
#[derive(uniffi::Record)]
pub struct QrImage {
    /// 二维码唯一标识，后续 `poll` 必须用它；与内部 passport 会话绑定
    pub sign: String,
    /// PNG 的 data URL（"data:image/png;base64,..."），Kotlin 侧去前缀后解码成 Bitmap
    pub image_base64: String,
}

/// 扫码成功后可直接落盘的凭证（字段对齐 BaiduCredentials 所需）
///
/// 缺省值给空串（非 null）：Kotlin 侧再按 isEmpty 转 null，与 WebView 抓取路径一致。
#[derive(uniffi::Record)]
pub struct QrAccount {
    pub uid: i64,
    pub username: String,
    pub bduss: String,
    pub stoken: String,
    pub ptoken: String,
    pub baiduid: String,
    pub passid: String,
    /// 完整 Cookie 串（"k=v; k=v"），与 backend parse_cookie_string / WebView 抓取同格式
    pub raw_cookie: String,
    /// 核心固定用的桌面 UA（扫码是桌面 passport 流程，登录即带 PTOKEN）
    pub user_agent: String,
}

/// 一次 `poll` 的结果
#[derive(uniffi::Enum)]
pub enum ScanOutcome {
    /// 等待扫码
    Waiting,
    /// 已扫码，等待用户在手机上确认
    Scanned,
    /// 二维码过期，需重新 generate
    Expired,
    /// 登录失败（换 BDUSS 出错等），reason 可展示
    Failed { reason: String },
    /// 登录成功，携带完整凭证
    Success { account: QrAccount },
}

/// 有状态的扫码登录会话。
///
/// 用 UniFFI Object 而非两个自由函数：内部 `QRCodeAuth` 持有带 cookie_store 的
/// `reqwest::Client` 与跨调用保存的 BAIDUID，`sign` 与 passport 会话绑定，
/// **generate 与后续 poll 必须是同一个实例**，否则 poll 换不到 BDUSS。
/// 实例由 Kotlin 侧（LoginActivity）持有到本次扫码结束。
#[derive(uniffi::Object)]
pub struct QrLogin {
    inner: QRCodeAuth,
}

#[uniffi::export]
impl QrLogin {
    /// 建会话：仅构造 HTTP client，不发网络请求，可在主线程调。
    #[uniffi::constructor]
    pub fn new() -> Result<Self, CoreError> {
        let inner = QRCodeAuth::new().map_err(to_core_error)?;
        Ok(Self { inner })
    }

    /// 生成登录二维码（取 sign + 下载 PNG）。阻塞，须在 IO 线程调。
    pub fn generate(&self) -> Result<QrImage, CoreError> {
        let qr: QRCode = runtime()
            .block_on(async { self.inner.generate_qrcode().await })
            .map_err(to_core_error)?;
        Ok(QrImage {
            sign: qr.sign,
            image_base64: qr.image_base64,
        })
    }

    /// 轮询一次扫码状态；成功时在核心内部已完成 confirm 换 BDUSS 并带回凭证。阻塞，须在 IO 线程调。
    pub fn poll(&self, sign: String) -> Result<ScanOutcome, CoreError> {
        let status = runtime()
            .block_on(async { self.inner.poll_status(&sign).await })
            .map_err(to_core_error)?;
        Ok(match status {
            QRCodeStatus::Waiting => ScanOutcome::Waiting,
            QRCodeStatus::Scanned => ScanOutcome::Scanned,
            QRCodeStatus::Expired => ScanOutcome::Expired,
            QRCodeStatus::Failed { reason } => ScanOutcome::Failed { reason },
            QRCodeStatus::Success { user, .. } => ScanOutcome::Success {
                account: qr_account_of(user),
            },
        })
    }
}

fn qr_account_of(user: UserAuth) -> QrAccount {
    let bduss = user.bduss;
    // 兜底：万一 confirm 没攒到 cookie 串，至少拼出 BDUSS，保证凭证可用
    let raw_cookie = user
        .cookies
        .filter(|c| !c.is_empty())
        .unwrap_or_else(|| format!("BDUSS={}", bduss));
    QrAccount {
        uid: user.uid as i64,
        username: user.username,
        bduss,
        stoken: user.stoken.unwrap_or_default(),
        ptoken: user.ptoken.unwrap_or_default(),
        baiduid: user.baiduid.unwrap_or_default(),
        passid: user.passid.unwrap_or_default(),
        raw_cookie,
        user_agent: USER_AGENT.to_string(),
    }
}

// ==================== 本地文件加解密（复用后端 EncryptionService，格式与原版逐字节一致） ====================
//
// 这三个函数是**纯本地 CPU/IO**：不碰凭证、不发网络，直接对真实文件路径加/解密。
// 复用 backend 的 `EncryptionService`（AES-256-GCM 分块），保证手机加密出的文件
// 后端/decrypt-cli 能解、后端加密的手机也能解——即「算法和原版一致、功能兼容」。
// 加密文件名（当前后缀见 `EncryptionNaming.ENCRYPTED_EXT`）的生成与识别（纯名称启发式）
// 留在 Kotlin 侧，无需 FFI——这三个函数只处理文件内容，不关心文件名/后缀长什么样。

/// 生成新的主密钥（Base64 的 32 字节），与后端 `generate_master_key_base64` 同源。
#[uniffi::export]
pub fn encryption_generate_key() -> String {
    EncryptionService::generate_master_key_base64()
}

/// 把明文文件加密成后端兼容的加密格式（AES-256-GCM 分块），返回加密后字节数。
///
/// `key_base64`：32 字节主密钥的 Base64；非法长度/格式抛 `Internal`。
/// `input_path`/`output_path`：真实文件系统绝对路径（同步 std::fs，调用方须在 IO 线程）。
#[uniffi::export]
pub fn encryption_encrypt_file(
    key_base64: String,
    input_path: String,
    output_path: String,
) -> Result<i64, CoreError> {
    let svc = EncryptionService::from_base64_key(&key_base64, EncryptionAlgorithm::Aes256Gcm)
        .map_err(to_core_error)?;
    let meta = svc
        .encrypt_file_chunked(Path::new(&input_path), Path::new(&output_path))
        .map_err(to_core_error)?;
    Ok(meta.encrypted_size as i64)
}

/// 把后端兼容的加密格式解密回明文文件，返回原始字节数。
///
/// 与 [encryption_encrypt_file] 对称：同主密钥、AES-256-GCM 分块。文件头魔数不符/密钥错抛 `Internal`。
#[uniffi::export]
pub fn encryption_decrypt_file(
    key_base64: String,
    input_path: String,
    output_path: String,
) -> Result<i64, CoreError> {
    let svc = EncryptionService::from_base64_key(&key_base64, EncryptionAlgorithm::Aes256Gcm)
        .map_err(to_core_error)?;
    let size = svc
        .decrypt_file(Path::new(&input_path), Path::new(&output_path))
        .map_err(to_core_error)?;
    Ok(size as i64)
}

// namespace 决定生成绑定的 object 名（baidupcs_core）；包名由 uniffi.toml 控制，
// 需与 CoreBridge 的 import（com.baidupcs.rust.core）保持一致。
uniffi::setup_scaffolding!("baidupcs_core");
