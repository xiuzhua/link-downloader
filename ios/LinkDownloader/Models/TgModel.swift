import Foundation
import UIKit

let TG_PROVIDER = "telegram"
let TG_BATCH = 100
let TG_SAVED_URL = "tg://saved"
let TG_PRIVATE_KINDS: Set<String> = ["bot", "saved"]
/// Scan categories supported by the engine (telegram/media.go Kinds), in UI order. "post" = the linked message itself.
let TG_KINDS: [String] = ["video", "audio", "voice", "round", "file"]
let TG_KIND_NAMES: [String: String] = [
    "post": "这条消息",
    "video": "视频",
    "audio": "音频",
    "voice": "语音",
    "round": "视频消息",
    "file": "文件",
]

/// Same card for the same channel / message (port of Android TgModel.linkKey).
func tgLinkKey(_ l: [String: Any]) -> String {
    let url = (l["url"] as? String) ?? (l["raw"] as? String) ?? ""
    let username = (l["username"] as? String) ?? ""
    let channel = (l["channel"] as? NSNumber)?.int64Value ?? 0
    let invite = (l["invite"] as? String) ?? ""
    let post = (l["post"] as? NSNumber)?.intValue ?? 0
    let base: String
    if ((l["saved"] as? Bool) ?? false) || url == TG_SAVED_URL {
        base = "saved"
    } else if !username.isEmpty {
        base = "u:" + username.lowercased()
    } else if channel != 0 {
        base = "c:\(channel)"
    } else {
        base = "i:" + (invite.isEmpty ? url : invite)
    }
    return "\(base)/\(post)"
}

let TG_PEER_KINDS: [String: String] = [
    "channel": "频道",
    "group": "群组",
    "chat": "群组",
    "supergroup": "超级群组",
    "user": "对话",
    "bot": "机器人",
    "saved": "Saved Messages",
]

func tgDur(_ seconds: Int) -> String {
    if seconds <= 0 { return "" }
    let h = seconds / 3600
    let m = (seconds % 3600) / 60
    let s = seconds % 60
    if h > 0 { return String(format: "%d:%02d:%02d", h, m, s) }
    return String(format: "%d:%02d", m, s)
}

func tgDate(_ ts: Int64) -> String {
    if ts <= 0 { return "" }
    let d = Date(timeIntervalSince1970: TimeInterval(ts))
    let df = DateFormatter()
    df.locale = Locale(identifier: "zh_CN")
    let cal = Calendar.current
    df.dateFormat = cal.isDate(d, equalTo: Date(), toGranularity: .year) ? "MM-dd" : "yyyy-MM-dd"
    return df.string(from: d)
}

func tgFmtCount(_ n: Int) -> String {
    if n >= 10000 {
        return String(format: "%.1f 万", Double(n) / 10000.0)
    }
    return "\(n)"
}

func fileIcon(_ name: String, isDir: Bool = false) -> String {
    if isDir { return "folder" }
    let ext = (name as NSString).pathExtension.lowercased()
    switch ext {
    case "mp4", "mkv", "mov", "webm", "avi", "flv", "ts", "m4v", "wmv":
        return "film"
    case "mp3", "m4a", "flac", "wav", "ogg", "aac", "opus", "wma":
        return "music"
    case "jpg", "jpeg", "png", "webp", "gif", "heic", "bmp", "svg":
        return "image"
    default:
        return "file_text"
    }
}

func tgKindIcon(_ kind: String, _ name: String) -> String {
    switch kind {
    case "video", "round": return "film"
    case "audio", "voice": return "music"
    case "photo": return "image"
    case "post": return "file_text"
    default: return fileIcon(name)
    }
}

@MainActor
final class TgItem: ObservableObject, Identifiable {
    let id: String
    let msgId: Int
    let kind: String
    let name: String
    let title: String
    let caption: String
    let size: Int64
    let duration: Int
    let width: Int
    let height: Int
    let date: Int64
    let thumb: UIImage?

    @Published var checked: Bool = false
    @Published var state: String = "" // "", "queued", "done"
    @Published var open: Bool = false

    init(dict: [String: Any]) {
        let parsedId: String
        if let s = dict["id"] as? String {
            parsedId = s
        } else if let n = dict["id"] as? NSNumber {
            parsedId = n.stringValue
        } else {
            parsedId = ""
        }
        self.id = parsedId
        self.msgId = (dict["msgId"] as? NSNumber)?.intValue ?? (Int(parsedId) ?? 0)
        self.kind = (dict["kind"] as? String) ?? "file"
        let n = (dict["name"] as? String) ?? ""
        self.name = n
        let t = (dict["title"] as? String) ?? ""
        self.title = t.isEmpty ? (n.isEmpty ? "文件 #\(parsedId)" : n) : t
        self.caption = (dict["caption"] as? String) ?? ""
        self.size = (dict["size"] as? NSNumber)?.int64Value ?? 0
        self.duration = (dict["duration"] as? NSNumber)?.intValue ?? 0
        self.width = (dict["width"] as? NSNumber)?.intValue ?? 0
        self.height = (dict["height"] as? NSNumber)?.intValue ?? 0
        self.date = (dict["date"] as? NSNumber)?.int64Value ?? 0
        let rawThumb = ((dict["thumb"] as? String) ?? "").components(separatedBy: ",").last ?? ""
        if !rawThumb.isEmpty, let data = Data(base64Encoded: rawThumb, options: .ignoreUnknownCharacters) {
            self.thumb = UIImage(data: data)
        } else {
            self.thumb = nil
        }
    }
}

struct TgScan {
    let kind: String
    var items: [TgItem] = []
    var done: Bool = false
    /// Engine's ScanResult.loaded: files found so far in this kind.
    var loaded: Int = 0
    /// Engine's ScanResult.total: Telegram's count for this kind.
    var total: Int = 0
}

@MainActor
final class TgShare: ObservableObject, Identifiable {
    let id: String = UUID().uuidString
    let detected: [String: Any]
    let url: String

    @Published var state: String = "opening" // opening, login, list, error
    @Published var session: String = ""
    @Published var title: String = ""
    @Published var peerKind: String = "channel"
    @Published var username: String = ""
    @Published var channelId: Int64 = 0
    @Published var members: Int = 0
    @Published var about: String = ""
    @Published var note: String = ""
    @Published var postError: String = ""
    @Published var error: String = ""
    @Published var kind: String = ""
    @Published var query: String = ""
    @Published var scans: [String: TgScan] = [:]
    @Published var counts: [String: Int] = [:]
    @Published var scanProgress: String = ""
    @Published var scanning: Bool = false
    /// Kind currently being scanned ("" when idle).
    @Published var scanKind: String = ""
    @Published var adding: Bool = false
    @Published var batchIds: [Int64] = []

    let key: String
    var saveDir: String = ""
    var reqId: Int64 = 0
    var scanReqId: Int64 = 0
    var byId: [String: TgItem] = [:]

    init(detected: [String: Any]) {
        self.detected = detected
        self.key = tgLinkKey(detected)
        let rawUrl = (detected["url"] as? String) ?? (detected["raw"] as? String) ?? ""
        self.url = rawUrl
        self.username = (detected["username"] as? String) ?? ""
        self.channelId = (detected["channel"] as? NSNumber)?.int64Value ?? 0
        let isSaved = ((detected["saved"] as? Bool) ?? false) || rawUrl == TG_SAVED_URL
        self.peerKind = isSaved ? "saved" : ((detected["kind"] as? String) ?? "channel")
        let t = (detected["title"] as? String) ?? ""
        self.title = !t.isEmpty ? t : (isSaved ? "Saved Messages" : (username.isEmpty ? rawUrl : "@\(username)"))
    }

    func visible() -> [TgItem] {
        let base = scans[kind]?.items ?? []
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty { return base }
        return base.filter {
            $0.title.lowercased().contains(q)
            || $0.name.lowercased().contains(q)
            || $0.caption.lowercased().contains(q)
        }
    }

    func picked() -> [TgItem] {
        byId.values.filter { $0.checked }.sorted { (Int64($0.id) ?? 0) > (Int64($1.id) ?? 0) }
    }

    /// Link to the message; bot chats and Saved Messages have none (returns "").
    func messageUrl(_ item: TgItem) -> String {
        if TG_PRIVATE_KINDS.contains(peerKind) { return "" }
        if !username.isEmpty { return "https://t.me/\(username)/\(item.msgId)" }
        if channelId > 0 { return "https://t.me/c/\(channelId)/\(item.msgId)" }
        return ""
    }

    /// Tabs to show: "post" only when the link pointed at a message with files, then kinds that have files.
    func tabs() -> [String] {
        var out: [String] = []
        if !(scans["post"]?.items.isEmpty ?? true) { out.append("post") }
        out.append(contentsOf: TG_KINDS.filter { (counts[$0] ?? 0) > 0 })
        return out
    }
}

@MainActor
final class TgLogin: ObservableObject, Identifiable {
    let id: String = UUID().uuidString
    @Published var mode: String // "phone", "qr", "api"
    @Published var stage: String = "" // "", "qr", "code", "password", "done", "error"
    @Published var status: String = ""
    @Published var error: Bool = false
    @Published var busy: Bool = false
    @Published var qr: UIImage?
    @Published var qrPng: Data?
    @Published var qrSeq: Int = -1
    @Published var expiresIn: Int = 0
    @Published var codeVia: String = ""
    @Published var codeLen: Int = 0
    @Published var nextVia: String = ""
    @Published var hint: String = ""

    init(mode: String) {
        self.mode = mode
    }
}

@MainActor
final class TgPicker: ObservableObject, Identifiable {
    let id: String = UUID().uuidString
    @Published var search: String = ""
    @Published var dialogs: [[String: Any]]?
    @Published var checked: Set<String> = []
    @Published var error: String = ""
}

@MainActor
final class TgModel: ObservableObject {
    @Published var shares: [TgShare] = []
    @Published var status: [String: Any] = [:]
    @Published var login: TgLogin?
    @Published var picker: TgPicker?

    weak var vm: AppViewModel?
    private var afterLogin: (() -> Void)?
    private var scannedIds: Set<String> = []
    private var hooked = false

    func attach(to vm: AppViewModel) {
        self.vm = vm
        setupHooksIfNeeded()
    }

    private func setupHooksIfNeeded() {
        guard !hooked else { return }
        hooked = true
        let eng = PanEngine.shared

        let prevReady = eng.onReady
        eng.onReady = { [weak self] in
            prevReady?()
            Task { @MainActor in
                self?.onEngineReady()
            }
        }

        let prevTg = eng.onTgScanProgress
        eng.onTgScanProgress = { [weak self] data in
            prevTg?(data)
            let o = data
            // Engine sends telegram.ScanProgress {sessionId, kind, loaded, total}
            let sid = (o["sessionId"] as? String) ?? ""
            let kind = (o["kind"] as? String) ?? ""
            let loaded = (o["loaded"] as? NSNumber)?.intValue ?? 0
            let total = (o["total"] as? NSNumber)?.intValue ?? 0
            Task { @MainActor in
                guard !sid.isEmpty,
                      let s = self?.shares.first(where: { $0.session == sid }),
                      s.scanning, kind == s.scanKind else { return }
                s.scanProgress = total > 0 ? "正在扫描 \(loaded) / \(total)" : "正在扫描 \(loaded)"
            }
        }

        if eng.alive {
            onEngineReady()
        }
    }

    private func onEngineReady() {
        refreshStatus()
        shares.filter { $0.state == "opening" && $0.reqId == 0 }.forEach { open($0) }
    }

    func rootURL() -> URL {
        StorageManager.telegramDownloadRootURL
    }

    func safeDirName(_ title: String) -> String {
        let cleaned = StorageManager.safeName(title, maxLen: 60)
        return cleaned.isEmpty ? "Telegram" : cleaned
    }

    /// Returns how many cards started opening (a link already listed but in error/login state is opened again).
    func addLinks(_ list: [[String: Any]]) -> Int {
        var n = 0
        var again = 0
        for d in list {
            let url = (d["url"] as? String) ?? (d["raw"] as? String) ?? ""
            if url.isEmpty { continue }
            let key = tgLinkKey(d)
            if let old = shares.first(where: { $0.key == key || $0.url == url }) {
                if old.state == "error" || old.state == "login" {
                    open(old)
                    again += 1
                }
                continue
            }
            let s = TgShare(detected: d)
            shares.insert(s, at: n)
            n += 1
            open(s)
        }
        return n + again
    }

    /// Cancels in-flight open/scan/download requests and releases the engine session.
    private func close(_ s: TgShare) {
        if s.reqId != 0 { PanEngine.shared.cancel(requestId: s.reqId) }
        if s.scanReqId != 0 { PanEngine.shared.cancel(requestId: s.scanReqId) }
        s.reqId = 0
        s.scanReqId = 0
        s.scanning = false
        s.scanKind = ""
        s.scanProgress = ""
        s.adding = false
        if !s.session.isEmpty {
            PanEngine.shared.call("tgClose", params: ["sessionId": s.session])
        }
        s.session = ""
    }

    func open(_ s: TgShare) {
        if !PanEngine.shared.alive {
            s.state = "opening"
            s.error = ""
            return
        }
        close(s)
        s.state = "opening"
        s.error = ""
        s.note = ""
        s.postError = ""
        s.about = ""
        s.scans.removeAll()
        s.byId.removeAll()
        s.counts.removeAll()

        s.reqId = PanEngine.shared.call("tgOpen", params: ["url": s.url]) { [weak self, weak s] res, err in
            guard let self else { return }
            guard let s, self.shares.contains(where: { $0 === s }) else {
                // Card was removed while opening: release the session the engine just made
                if let sid = (res as? [String: Any])?["sessionId"] as? String, !sid.isEmpty {
                    PanEngine.shared.call("tgClose", params: ["sessionId": sid])
                }
                return
            }
            s.reqId = 0
            guard err.isEmpty, let o = res as? [String: Any] else {
                let needLogin = err.contains("请先登录") || err.contains("登录已") || err.contains("API ID")
                s.state = needLogin ? "login" : "error"
                s.error = err.isEmpty ? "打开失败" : err
                return
            }
            if (o["needLogin"] as? Bool) == true {
                s.state = "login"
                s.error = (o["error"] as? String) ?? "请先登录 Telegram"
                return
            }
            s.session = (o["sessionId"] as? String) ?? ""
            let t = (o["title"] as? String) ?? ""
            if !t.isEmpty { s.title = t }
            s.peerKind = (o["kind"] as? String) ?? s.peerKind
            if let u = o["username"] as? String, !u.isEmpty { s.username = u }
            if let c = (o["peerId"] as? NSNumber)?.int64Value, c > 0 { s.channelId = c }
            s.members = (o["members"] as? NSNumber)?.intValue ?? 0
            s.about = (o["about"] as? String) ?? ""
            s.note = (o["note"] as? String) ?? ""
            s.postError = (o["postError"] as? String) ?? ""
            if let cnts = o["counts"] as? [String: Any] {
                var m: [String: Int] = [:]
                for (k, v) in cnts {
                    if let n = v as? NSNumber { m[k] = n.intValue }
                }
                s.counts = m
            }
            s.saveDir = self.rootURL().appendingPathComponent(self.safeDirName(s.title), isDirectory: true).path

            let post = (o["postItems"] as? [[String: Any]]) ?? []
            if !post.isEmpty {
                let items = post.map { TgItem(dict: $0) }
                items.forEach { s.byId[$0.id] = $0 }
                var scanObj = TgScan(kind: "post")
                scanObj.items = items
                scanObj.loaded = items.count
                scanObj.total = items.count
                scanObj.done = true
                s.scans["post"] = scanObj
                self.markFiles(s, list: items)
                items.forEach { if $0.state != "done" { $0.checked = true } }
                s.kind = "post"
            } else {
                s.kind = TG_KINDS.first(where: { (s.counts[$0] ?? 0) > 0 }) ?? "video"
            }
            s.state = "list"
            if s.kind != "post" && (s.counts[s.kind] ?? 0) > 0 {
                self.scan(s, kind: s.kind, limit: TG_BATCH)
            }
        }
    }

    /// limit 0 = scan everything that is left (the engine then reports tgScanProgress).
    func scan(_ s: TgShare, kind: String, limit: Int) {
        guard s.scanReqId == 0, !s.session.isEmpty, kind != "post", TG_KINDS.contains(kind) else { return }
        s.scanning = true
        s.scanKind = kind
        s.scanProgress = ""
        s.scanReqId = PanEngine.shared.call("tgScan", params: [
            "sessionId": s.session,
            "kind": kind,
            "limit": max(0, limit),
        ]) { [weak self, weak s] res, err in
            guard let self, let s else { return }
            s.scanReqId = 0
            s.scanning = false
            s.scanKind = ""
            s.scanProgress = ""
            guard self.shares.contains(where: { $0 === s }) else { return }
            if !err.isEmpty {
                if err.contains("过期") {
                    self.vm?.toast("打开太久了，已重新打开")
                    self.open(s)
                } else if err != "已取消" {
                    self.vm?.toast("扫描失败：\(err)")
                }
                return
            }
            guard let o = res as? [String: Any] else { return }
            let rawItems = (o["items"] as? [[String: Any]]) ?? []
            var existing = s.scans[kind] ?? TgScan(kind: kind)
            var have = Set(existing.items.map { $0.id })
            var added: [TgItem] = []
            for raw in rawItems {
                let fresh = TgItem(dict: raw)
                let item = s.byId[fresh.id] ?? fresh
                if s.byId[item.id] == nil { s.byId[item.id] = item }
                if have.insert(item.id).inserted { added.append(item) }
            }
            self.markFiles(s, list: added)
            existing.items.append(contentsOf: added)
            existing.loaded = (o["loaded"] as? NSNumber)?.intValue ?? existing.items.count
            existing.total = (o["total"] as? NSNumber)?.intValue ?? 0
            existing.done = (o["done"] as? Bool) ?? false
            s.scans[kind] = existing
            // Switched tabs while this kind was scanning: start the first batch of the tab now shown
            if s.kind != kind, s.scans[s.kind] == nil, (s.counts[s.kind] ?? 0) > 0 {
                self.scan(s, kind: s.kind, limit: TG_BATCH)
            }
        }
    }

    func scanMore(_ s: TgShare) {
        scan(s, kind: s.kind, limit: TG_BATCH)
    }

    func scanAll(_ s: TgShare) {
        scan(s, kind: s.kind, limit: 0)
    }

    func stopScan(_ s: TgShare) {
        if s.scanReqId != 0 {
            PanEngine.shared.interrupt(requestId: s.scanReqId) // already-scanned items still come back
            s.scanProgress = "正在停止…"
        }
    }

    func remove(_ s: TgShare) {
        close(s)
        shares.removeAll { $0.id == s.id }
        vm?.onCardsEmptyCheck()
    }

    func clear() {
        shares.forEach { close($0) }
        shares.removeAll()
    }

    func switchKind(_ s: TgShare, kind: String) {
        if kind == s.kind { return }
        s.kind = kind
        if kind != "post" && s.scans[kind] == nil && s.scanReqId == 0 {
            scan(s, kind: kind, limit: TG_BATCH)
        }
    }

    func setAll(_ s: TgShare, _ on: Bool) {
        for item in s.visible() {
            if !on || item.state != "done" {
                item.checked = on
            }
        }
    }

    func only(_ s: TgShare, item: TgItem) {
        s.byId.values.forEach { $0.checked = false }
        item.checked = true
    }

    private static var lastBatchId: Int64 = 0

    /// Unique batch id (port of Android PanModel.newBatchId): never below now-ms, always above every existing batch id.
    private func newBatchId() -> Int64 {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let maxExisting = vm?.pan.batches.map { $0.id }.max() ?? 0
        let id = max(nowMs, maxExisting + 1, TgModel.lastBatchId + 1)
        TgModel.lastBatchId = id
        return id
    }

    private func markFiles(_ s: TgShare, list: [TgItem]) {
        guard !s.saveDir.isEmpty else { return }
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: s.saveDir) else { return }
        let set = Set(names)
        for item in list {
            if set.contains(item.name) && item.state != "queued" {
                item.state = "done"
            }
        }
    }

    // MARK: - Download

    func download(_ s: TgShare) {
        guard !s.adding, s.state == "list" else { return }
        let picked = s.picked()
        guard !picked.isEmpty else {
            vm?.toast("还没有勾选要下载的文件")
            return
        }
        let dirPath = s.saveDir.isEmpty ? rootURL().appendingPathComponent(safeDirName(s.title), isDirectory: true).path : s.saveDir
        let dirURL = URL(fileURLWithPath: dirPath, isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: dirURL, withIntermediateDirectories: true)
        } catch {
            vm?.toast("无法创建 Telegram 下载目录：\(error.localizedDescription)")
            return
        }
        s.adding = true
        let title = picked.count == 1 ? picked[0].title : "\(s.title) · \(picked.count) 个文件"
        let ids = picked.map { $0.id }
        s.reqId = PanEngine.shared.call("tgDownload", params: [
            "sessionId": s.session,
            "ids": ids,
            "saveDir": dirURL.path,
        ]) { [weak self, weak s] res, err in
            guard let self, let s else { return }
            s.reqId = 0
            s.adding = false
            if !err.isEmpty {
                if err.contains("过期") {
                    self.vm?.toast("频道打开太久了，已重新打开，请重新勾选后再点下载")
                    self.open(s)
                } else {
                    self.vm?.toast("添加失败：\(err)")
                }
                return
            }
            guard let o = res as? [String: Any] else { return }
            let added = (o["added"] as? [[String: Any]]) ?? []
            let errors = (o["errors"] as? [String]) ?? []
            if added.isEmpty {
                let firstErr = errors.first ?? ""
                self.vm?.toast("没有加入任何文件" + (firstErr.isEmpty ? "" : "：\(firstErr)"))
                return
            }
            let taskIds = added.compactMap { $0["id"] as? String }
            for item in added {
                let t = PanTask.from(item)
                if !t.id.isEmpty && PanEngine.shared.tasks[t.id] == nil {
                    PanEngine.shared.tasks[t.id] = t
                }
            }
            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
            let batch = PanBatch(
                id: self.newBatchId(),
                provider: TG_PROVIDER,
                title: title,
                url: s.url,
                saveDir: dirURL.path,
                taskIds: taskIds,
                ts: nowMs,
                state: "active"
            )
            if self.vm?.cloud.wanted == true {
                self.vm?.cloud.flagBatch(batch.id)
            }
            self.vm?.pan.addBatch(batch)
            s.batchIds.append(batch.id)
            for p in picked {
                p.checked = false
                p.state = "queued"
            }
            BackgroundKeeper.shared.updateActiveState(hasActiveWork: true, keepAwake: true)
            let errNote = errors.isEmpty ? "" : "（\(errors.count) 个没加进去）"
            self.vm?.toast("✓ 已开始下载 \(taskIds.count) 个文件\(errNote)")
        }
    }

    func onTasks() {
        let done = PanEngine.shared.tasks.values.filter {
            $0.provider == TG_PROVIDER && $0.status == "completed" && !$0.filePath.isEmpty
        }
        let fresh = done.filter { scannedIds.insert($0.id).inserted }.map { $0.filePath }
        guard !fresh.isEmpty else { return }

        let names = Set(fresh.map { URL(fileURLWithPath: $0).lastPathComponent })
        for s in shares {
            for item in s.byId.values where names.contains(item.name) {
                item.state = "done"
            }
        }

        if DownloadRepo.shared.saveToPhotos {
            for path in fresh {
                let url = URL(fileURLWithPath: path)
                let ext = url.pathExtension.lowercased()
                let isVid = StorageManager.isVideoExtension(ext)
                let isImg = ["jpg", "jpeg", "png", "webp", "heic"].contains(ext)
                if isVid || isImg {
                    Task { _ = try? await StorageManager.saveMediaToPhotos(fileURL: url, isVideo: isVid) }
                }
            }
        }
    }

    func onFilesDeleted(_ paths: [String]) {
        let names = Set(paths.map { URL(fileURLWithPath: $0).lastPathComponent })
        for s in shares {
            for item in s.byId.values where names.contains(item.name) && item.state == "done" {
                item.state = ""
            }
        }
    }

    // MARK: - Login & Dialogs Picker

    func refreshStatus(_ onDone: (([String: Any]) -> Void)? = nil) {
        _ = PanEngine.shared.call("tgStatus") { [weak self] res, _ in
            guard let self, let o = res as? [String: Any] else { return }
            self.status = o
            onDone?(o)
        }
    }

    func startLogin(after: (() -> Void)? = nil) {
        guard PanEngine.shared.alive else {
            let err = PanEngine.shared.error
            vm?.toast(err.isEmpty ? "解析组件还没启动好，请稍后再试" : err)
            return
        }
        afterLogin = after
        refreshStatus { [weak self] st in
            let hasApi = (st["hasApi"] as? Bool) ?? false
            self?.login = TgLogin(mode: hasApi ? "phone" : "api")
        }
    }

    func setMode(_ l: TgLogin, mode: String) {
        guard !l.busy else { return }
        _ = PanEngine.shared.call("tgCancelLogin")
        l.mode = mode
        l.stage = ""
        l.status = ""
        l.error = false
        if mode == "qr" { requestQr(l) }
    }

    func requestQr(_ l: TgLogin) {
        l.stage = ""
        l.qr = nil
        l.qrPng = nil
        l.qrSeq = -1
        l.status = "正在连接 Telegram…"
        l.error = false
        _ = PanEngine.shared.call("tgLoginQR") { [weak self, weak l] res, err in
            guard let self, let l, self.login === l, l.mode == "qr" else { return }
            guard err.isEmpty, let o = res as? [String: Any] else {
                l.status = "获取二维码失败：\(err)"
                l.error = true
                return
            }
            self.apply(l, st: o)
        }
    }

    func poll(_ l: TgLogin) {
        guard login === l, ["qr", "code", "password"].contains(l.stage) else { return }
        _ = PanEngine.shared.call("tgLoginState") { [weak self, weak l] res, _ in
            guard let self, let l, self.login === l, let o = res as? [String: Any] else { return }
            self.apply(l, st: o)
        }
    }

    func sendCode(_ l: TgLogin, phone: String) {
        let p = phone.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !p.isEmpty, !l.busy else { return }
        l.busy = true
        l.status = "正在发送验证码…"
        l.error = false
        _ = PanEngine.shared.call("tgSendCode", params: ["phone": p]) { [weak self, weak l] res, err in
            guard let self, let l else { return }
            l.busy = false
            guard self.login === l else { return }
            guard err.isEmpty, let o = res as? [String: Any] else {
                l.status = err
                l.error = true
                return
            }
            self.apply(l, st: o)
        }
    }

    func resendCode(_ l: TgLogin) {
        _ = PanEngine.shared.call("tgResendCode") { [weak self, weak l] res, err in
            guard let self, let l, self.login === l else { return }
            guard err.isEmpty, let o = res as? [String: Any] else {
                l.status = err
                l.error = true
                return
            }
            self.apply(l, st: o)
        }
    }

    func signIn(_ l: TgLogin, code: String) {
        let c = code.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !c.isEmpty, !l.busy else { return }
        l.busy = true
        l.status = "正在登录…"
        l.error = false
        _ = PanEngine.shared.call("tgSignIn", params: ["code": c]) { [weak self, weak l] res, err in
            guard let self, let l else { return }
            l.busy = false
            guard self.login === l else { return }
            guard err.isEmpty, let o = res as? [String: Any] else {
                l.status = err
                l.error = true
                return
            }
            self.apply(l, st: o)
        }
    }

    func password(_ l: TgLogin, pw: String) {
        guard !pw.isEmpty, !l.busy else { return }
        l.busy = true
        l.status = "正在验证密码…"
        l.error = false
        _ = PanEngine.shared.call("tgPassword", params: ["password": pw]) { [weak self, weak l] res, err in
            guard let self, let l else { return }
            l.busy = false
            guard self.login === l else { return }
            guard err.isEmpty, let o = res as? [String: Any] else {
                l.status = err
                l.error = true
                return
            }
            self.apply(l, st: o)
        }
    }

    func setApi(_ l: TgLogin, id: String, hash: String, reset: Bool = false) {
        var params: [String: Any]
        if reset {
            params = ["apiId": 0, "apiHash": ""]
        } else {
            guard let n = Int(id.trimmingCharacters(in: .whitespacesAndNewlines)) else {
                l.status = "api_id 应该是一串数字"
                l.error = true
                return
            }
            params = ["apiId": n, "apiHash": hash.trimmingCharacters(in: .whitespacesAndNewlines)]
        }
        _ = PanEngine.shared.call("tgSetApi", params: params) { [weak self, weak l] res, err in
            guard let self, let l else { return }
            guard err.isEmpty, let o = res as? [String: Any] else {
                l.status = err
                l.error = true
                return
            }
            self.status = o
            if (o["hasApi"] as? Bool) == true {
                self.setMode(l, mode: "phone")
            } else {
                l.status = "还没有可用的 API 凭据"
                l.error = true
            }
        }
    }

    private func apply(_ l: TgLogin, st: [String: Any]) {
        let stage = (st["stage"] as? String) ?? ""
        switch stage {
        case "qr":
            let seq = (st["qrSeq"] as? NSNumber)?.intValue ?? -1
            if seq != l.qrSeq {
                l.qrSeq = seq
                let b64 = ((st["qrImage"] as? String) ?? "").components(separatedBy: ",").last ?? ""
                if let data = Data(base64Encoded: b64, options: .ignoreUnknownCharacters),
                   let img = UIImage(data: data) {
                    l.qrPng = data
                    l.qr = img
                }
            }
            l.expiresIn = (st["expiresIn"] as? NSNumber)?.intValue ?? 0
            l.status = "等待扫码…"
            l.error = false
        case "code":
            l.codeVia = (st["codeVia"] as? String) ?? ""
            l.codeLen = (st["codeLen"] as? NSNumber)?.intValue ?? 0
            l.nextVia = (st["nextVia"] as? String) ?? ""
            if !l.error { l.status = "" }
        case "password":
            l.hint = (st["hint"] as? String) ?? ""
            if l.stage != "password" {
                l.status = ""
                l.error = false
            }
        case "done":
            login = nil
            let who = ((st["user"] as? [String: Any])?["name"] as? String) ?? ""
            vm?.toast("✓ 已登录 Telegram" + (who.isEmpty ? "" : "：\(who)"))
            refreshStatus()
            shares.filter { $0.state == "login" }.forEach { open($0) }
            afterLogin?()
            afterLogin = nil
            return
        case "error":
            let msg = (st["error"] as? String) ?? ""
            l.status = msg.isEmpty ? "登录失败" : msg
            l.error = true
        default:
            break
        }
        l.stage = stage
    }

    func cancelLogin() {
        login = nil
        afterLogin = nil
        _ = PanEngine.shared.call("tgCancelLogin")
    }

    func logout() {
        _ = PanEngine.shared.call("tgLogout") { [weak self] _, err in
            self?.vm?.toast(err.isEmpty ? "已退出 Telegram 登录" : "退出登录出错：\(err)")
            self?.refreshStatus()
        }
    }

    func openPicker() {
        guard PanEngine.shared.alive else {
            let err = PanEngine.shared.error
            vm?.toast(err.isEmpty ? "解析组件还没启动好，请稍后再试" : err)
            return
        }
        refreshStatus { [weak self] st in
            guard let self else { return }
            if (st["loggedIn"] as? Bool) != true {
                self.startLogin { self.openPicker() }
                return
            }
            let p = TgPicker()
            self.picker = p
            _ = PanEngine.shared.call("tgDialogs") { [weak self, weak p] res, err in
                guard let self, let p, self.picker === p else { return }
                guard err.isEmpty, let arr = res as? [[String: Any]] else {
                    p.error = "读取失败：\(err)"
                    return
                }
                p.dialogs = arr
            }
        }
    }

    func openPicked(_ p: TgPicker) {
        let urls = Array(p.checked)
        picker = nil
        guard !urls.isEmpty else { return }
        let links: [[String: Any]] = urls.map { u in
            var o: [String: Any] = ["url": u]
            if let range = u.range(of: #"https://t\.me/c/(\d+)"#, options: .regularExpression) {
                let sub = String(u[range]).replacingOccurrences(of: "https://t.me/c/", with: "")
                if let num = Int64(sub) { o["channel"] = num }
            } else if let range = u.range(of: #"https://t\.me/([A-Za-z0-9_]+)"#, options: .regularExpression) {
                let user = String(u[range]).replacingOccurrences(of: "https://t.me/", with: "")
                o["username"] = user
            }
            return o
        }
        vm?.openTelegramLinks(links)
    }
}
