import Foundation
import UIKit

let PAN_PROVIDERS: [String: String] = [
    "baidu": "百度网盘",
    "quark": "夸克网盘",
    "pan123": "123云盘",
    "mega": "Mega",
    "pikpak": "PikPak",
    "torrent": "BT 种子",
]

let PAN_LOGIN_PROVIDERS: [String] = ["baidu", "quark", "pan123", "pikpak"]
let PAN_BROWSER_LOGIN: Set<String> = ["pikpak"]
let PAN_STAGE_PROVIDERS: Set<String> = ["baidu", "quark", "pikpak"]

let PAN_LOGOS: [String: String] = [
    "baidu": "brand_baidupan",
    "quark": "brand_quark",
    "pan123": "brand_123pan",
    "mega": "brand_mega",
    "pikpak": "brand_pikpak",
    "torrent": "magnet",
]

enum TriState: Equatable {
    case off
    case on
    case indeterminate
}

@MainActor
final class PanNode: ObservableObject, Identifiable {
    let uid: String
    let id: String
    let name: String
    let lname: String
    let isDir: Bool
    let size: Int64
    let depth: Int
    let entry: [String: Any]
    weak var parent: PanNode?

    @Published var children: [PanNode] = []
    @Published var expanded: Bool = false
    @Published var loaded: Bool = false
    @Published var loading: Bool = false
    @Published var loadNote: String = ""
    /// 和 Android 一样默认全部勾上
    @Published var state: TriState = .on
    /// 还没读出来的内容算不算勾选：最后一次整个勾上 / 取消这个文件夹时的状态（文件夹读到一半时用）
    var restState: TriState = .on
    @Published var nameOpen: Bool = false
    @Published var nameCut: Bool = false

    init(entry: [String: Any], depth: Int, parent: PanNode? = nil) {
        let nodeId = (entry["id"] as? String) ?? UUID().uuidString
        self.uid = "\(nodeId)_\(UUID().uuidString.prefix(8))"
        self.id = nodeId
        let n = (entry["name"] as? String) ?? (entry["title"] as? String) ?? "未命名"
        self.name = n
        self.lname = n.lowercased()
        self.isDir = (entry["isDir"] as? Bool) ?? false
        self.size = (entry["size"] as? NSNumber)?.int64Value ?? 0
        self.depth = depth
        self.entry = entry
        self.parent = parent
    }
}

@MainActor
final class PanShare: ObservableObject, Identifiable {
    let id: String = UUID().uuidString
    var detected: [String: Any]
    let provider: String
    let providerName: String

    @Published var state: String = "opening" // opening, password, login, list, error
    @Published var title: String = ""
    @Published var session: String = ""
    @Published var error: String = ""
    /// 引擎的 downloadNote：不为空表示暂时不能下载及原因（如需要登录）
    @Published var note: String = ""
    /// 下载前的提醒（stageNote）：会先临时转存到你的网盘、还剩多少空间。只是提醒，不挡下载
    @Published var stage: String = ""
    /// 有文件放不下 / 下不全
    @Published var stageWarn: Bool = false
    /// 登录以后就能下（旁边放登录按钮）
    @Published var stageLogin: Bool = false
    @Published var pwdLabel: String = "提取码"
    @Published var pwdWrong: Bool = false
    @Published var code: String
    @Published var roots: [PanNode] = []
    @Published var query: String = ""
    @Published var treeLoading: Bool = false
    @Published var treeNote: String = ""
    @Published var adding: Bool = false
    @Published var addNote: String = ""
    @Published var batchIds: [Int64] = []

    var treeAsked: Set<String> = []
    var autoOpen: [PanNode] = []
    var reqId: Int64 = 0
    var treeReqId: Int64 = 0
    var stageSeq: Int = 0

    var linkId: String { (detected["id"] as? String) ?? "" }
    var key: String { PanModel.linkKey(detected) }

    var q: String { query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }

    /// 文件树（PanNode）里的勾选 / 展开 / 子项变了：卡片只观察 PanShare，要通知它重新算可见行、已选数和下载按钮
    func touch() { objectWillChange.send() }

    var shareUrl: String {
        (detected["url"] as? String) ?? (detected["raw"] as? String) ?? ""
    }

    init(detected: [String: Any]) {
        self.detected = detected
        let p = (detected["provider"] as? String) ?? ""
        self.provider = p
        self.providerName = PAN_PROVIDERS[p] ?? p
        self.code = (detected["pwd"] as? String) ?? (detected["code"] as? String) ?? ""
        self.title = (detected["title"] as? String) ?? shareUrl
    }
}

struct PanBatch: Identifiable, Codable {
    let id: Int64
    let provider: String
    let title: String
    let url: String
    let saveDir: String
    var taskIds: [String]
    let ts: Int64
    var state: String // "active", "done"

    var name: String {
        if provider == "telegram" { return "Telegram" }
        return PAN_PROVIDERS[provider] ?? provider
    }

    @MainActor
    func tasks() -> [PanTask] {
        let map = PanEngine.shared.tasks
        return taskIds.compactMap { map[$0] }
    }
}

struct BatchStats {
    let total: Int
    let done: Int
    let failed: Int
    let running: Int
    let queued: Int
    let paused: Int
    let size: Int64
    let downloaded: Int64
    let speed: Int64
    let verified: Int
    let phase: String
    let files: Int
    let needLogin: Bool
    let retrying: Bool

    var active: Int { running + queued }
    var progress: Double {
        if size > 0 { return min(1.0, max(0.0, Double(downloaded) / Double(size))) }
        if total > 0 { return Double(done) / Double(total) }
        return 0
    }
}

struct PanAccount: Identifiable {
    var id: String { provider }
    let provider: String
    let providerName: String
    let loggedIn: Bool
    var checked: Bool = false
    var expired: Bool = false
    var offline: Bool = false
    let nickname: String
    let vip: String
    let note: String
    let expiresAt: Int64

    static func from(_ o: [String: Any]) -> PanAccount {
        PanAccount(
            provider: (o["provider"] as? String) ?? "",
            providerName: (o["providerName"] as? String) ?? "",
            loggedIn: (o["loggedIn"] as? Bool) ?? false,
            checked: (o["checked"] as? Bool) ?? false,
            expired: (o["expired"] as? Bool) ?? false,
            offline: (o["offline"] as? Bool) ?? false,
            nickname: (o["nickname"] as? String) ?? "",
            vip: (o["vip"] as? String) ?? "",
            note: (o["note"] as? String) ?? "",
            expiresAt: (o["expiresAt"] as? NSNumber)?.int64Value ?? 0
        )
    }
}

@MainActor
final class PanLogin: ObservableObject, Identifiable {
    let id: String = UUID().uuidString
    let provider: String
    var name: String { PAN_PROVIDERS[provider] ?? provider }
    var web: Bool { PAN_BROWSER_LOGIN.contains(provider) }
    var title: String { web ? "登录 \(name)" : "登录\(name)" }

    @Published var qrId: String = ""
    @Published var hint: String = ""
    @Published var link: String = ""
    @Published var link2: String = ""
    @Published var status: String = ""
    @Published var expired: Bool = false
    @Published var image: UIImage?
    @Published var png: Data?

    init(provider: String) {
        self.provider = provider
        self.status = PAN_BROWSER_LOGIN.contains(provider) ? "正在连接 \(PAN_PROVIDERS[provider] ?? provider)…" : "正在获取二维码…"
    }
}

struct PanCaptcha: Identifiable {
    let id: String
    let provider: String
    let prompt: String
    let image: UIImage?
}

@MainActor
final class PanModel: ObservableObject {
    @Published var shares: [PanShare] = []
    @Published var batches: [PanBatch] = []
    @Published var accounts: [PanAccount] = []
    @Published var login: PanLogin?
    @Published var captcha: PanCaptcha?
    @Published var captchaBusy: Bool = false
    @Published var settingsVersion: Int = 0

    weak var vm: AppViewModel?
    private let batchesKey = "pan_batches_v1"
    private var warned: [Int64: Int] = [:]
    private var hooked = false

    init() {
        loadBatches()
    }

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

        let prevTasks = eng.onTasks
        eng.onTasks = { [weak self] in
            prevTasks?()
            Task { @MainActor in
                self?.checkBatches()
            }
        }

        let prevCaptcha = eng.onCaptcha
        eng.onCaptcha = { [weak self] in
            prevCaptcha?()
            Task { @MainActor in
                self?.fetchCaptcha()
            }
        }

        let prevAdd = eng.onAddProgress
        eng.onAddProgress = { [weak self] data in
            prevAdd?(data)
            // Go AddProgress：{sessionId, folders, files}
            let sid = (data["sessionId"] as? String) ?? ""
            let folders = (data["folders"] as? NSNumber)?.intValue ?? 0
            let files = (data["files"] as? NSNumber)?.intValue ?? 0
            Task { @MainActor in
                guard let self, !sid.isEmpty else { return }
                if let s = self.shares.first(where: { $0.adding && $0.session == sid }) {
                    s.addNote = "正在读取文件夹：已读 \(folders) 个，找到 \(files) 个文件"
                }
                if let s = self.shares.first(where: { $0.treeLoading && $0.session == sid }) {      // 搜索时读取全部文件夹
                    s.treeNote = "正在读取文件夹：已读 \(folders) 个…"
                }
            }
        }

        let prevList = eng.onListProgress
        eng.onListProgress = { [weak self] data in
            prevList?(data)
            // Go ListProgress：{sessionId, dirId, loaded, total, entries(只有第一次带第一页)}
            let sid = (data["sessionId"] as? String) ?? ""
            let dirId = (data["dirId"] as? String) ?? ""
            let loaded = (data["loaded"] as? NSNumber)?.intValue ?? 0
            let total = (data["total"] as? NSNumber)?.intValue ?? 0
            let entries = data["entries"] as? [[String: Any]]
            Task { @MainActor in
                self?.onListProgress(sid: sid, dirId: dirId, loaded: loaded, total: total, entries: entries)
            }
        }

        if eng.alive {
            onEngineReady()
        }
    }

    /// 大文件夹（几千个文件）要分很多页读：第一页一到就先显示出来，之后在文件夹那一行显示读到了多少
    private func onListProgress(sid: String, dirId: String, loaded: Int, total: Int, entries: [[String: Any]]?) {
        guard !sid.isEmpty, let s = shares.first(where: { !$0.session.isEmpty && $0.session == sid }),
              let n = findNode(s.roots, id: dirId) else { return }
        if !n.loading || n.loaded { return }
        n.loadNote = total > 0 ? "读取中 \(loaded)/\(total)" : "读取中 \(loaded) 项"
        guard let arr = entries, n.children.isEmpty else { return }
        n.children = arr.map { makeChild(parent: n, entry: $0) }
        s.touch()
    }

    private func onEngineReady() {
        refreshAccounts()
        refreshSettings()
        fetchCaptcha()
        checkBatches()
        shares.filter { $0.state == "opening" && $0.reqId == 0 }.forEach { open($0) }
    }

    private func loadBatches() {
        guard let data = UserDefaults.standard.data(forKey: batchesKey),
              let arr = try? JSONDecoder().decode([PanBatch].self, from: data) else {
            return
        }
        // 旧版本存下的重复编号（同一毫秒加进来的几批）：换成不重复的，不然列表 id 重复
        var top = arr.map(\.id).max() ?? 0
        var seen = Set<Int64>()
        var out: [PanBatch] = []
        var changed = false
        for b in arr {
            if seen.contains(b.id) {
                changed = true
                top += 1
                out.append(PanBatch(id: top, provider: b.provider, title: b.title, url: b.url, saveDir: b.saveDir,
                                    taskIds: b.taskIds, ts: b.ts, state: b.state))
                seen.insert(top)
            } else {
                out.append(b)
                seen.insert(b.id)
            }
        }
        batches = out
        if changed { saveBatches() }
    }

    /// 新的一批的编号。不能直接用当前时间：「全部下载」时好几批会在同一毫秒加进来，编号一样（和 Android newBatchId 一样）
    func newBatchId() -> Int64 {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        return max(nowMs, (batches.map(\.id).max() ?? 0) + 1)
    }

    /// 一个分享的编号（判断是不是已经在列表里）
    static func linkKey(_ link: [String: Any]) -> String {
        "\((link["provider"] as? String) ?? ""):\((link["id"] as? String) ?? "")"
    }

    func saveBatches() {
        if let data = try? JSONEncoder().encode(batches) {
            UserDefaults.standard.set(data, forKey: batchesKey)
        }
    }

    func addBatch(_ b: PanBatch) {
        batches.insert(b, at: 0)
        saveBatches()
    }

    func addDetected(_ list: [[String: Any]]) -> Int {
        var added = 0
        var again = 0
        for d in list {
            let url = (d["url"] as? String) ?? (d["raw"] as? String) ?? ""
            if url.isEmpty { continue }
            let key = PanModel.linkKey(d)
            let hasId = !((d["id"] as? String) ?? "").isEmpty
            if let old = shares.first(where: { (hasId && $0.key == key) || $0.shareUrl == url }) {
                // 上次没打开的（出错 / 要提取码）再打开一次
                if old.state == "error" || old.state == "password" {
                    let pwd = (d["pwd"] as? String) ?? ""
                    open(old, withCode: pwd.isEmpty ? nil : pwd)
                    again += 1
                }
                continue
            }
            let share = PanShare(detected: d)
            shares.insert(share, at: added)
            added += 1
            open(share)
        }
        return added + again
    }

    func open(_ s: PanShare, withCode newCode: String? = nil) {
        if let newCode { s.code = newCode }
        if s.reqId != 0 {
            PanEngine.shared.cancel(requestId: s.reqId)
            s.reqId = 0
        }
        if s.treeReqId != 0 {
            PanEngine.shared.cancel(requestId: s.treeReqId)
            s.treeReqId = 0
        }
        s.treeLoading = false
        s.state = "opening"
        s.error = ""
        s.stageSeq += 1
        s.stage = ""
        s.stageWarn = false
        s.stageLogin = false
        if !PanEngine.shared.alive {
            return
        }
        // 上一次的解析结果不要了：告诉引擎丢掉
        if !s.session.isEmpty {
            PanEngine.shared.call("closeShare", params: ["sessionId": s.session])
            s.session = ""
        }

        var params: [String: Any] = ["link": s.detected]
        if !s.code.isEmpty { params["pwd"] = s.code }

        s.reqId = PanEngine.shared.call("openShare", params: params) { [weak self, weak s] res, err in
            guard let self, let s else { return }
            s.reqId = 0
            if !err.isEmpty {
                if err.contains("登录") {
                    s.state = "login"
                } else {
                    s.state = "error"
                }
                s.error = err
                return
            }
            guard let o = res as? [String: Any] else {
                s.state = "error"
                s.error = "打开分享失败"
                return
            }
            // Go OpenResult：{sessionId, provider, providerName, title, entries, needPassword, passwordLabel, wrongPassword, downloadNote}
            if (o["needPassword"] as? Bool) == true {
                s.state = "password"
                let label = (o["passwordLabel"] as? String) ?? ""
                s.pwdLabel = label.isEmpty ? "提取码" : label
                s.pwdWrong = (o["wrongPassword"] as? Bool) ?? false
                s.error = ""
                return
            }

            s.session = (o["sessionId"] as? String) ?? ""
            s.note = (o["downloadNote"] as? String) ?? ""
            s.pwdWrong = false
            let items = (o["entries"] as? [[String: Any]]) ?? []
            s.roots = items.map { PanNode(entry: $0, depth: 0, parent: nil) }
            s.query = ""
            s.treeNote = ""
            s.treeAsked.removeAll()
            s.autoOpen.removeAll()
            let title = (o["title"] as? String) ?? ""
            if !title.isEmpty {
                s.title = title
            } else if let first = s.roots.first {
                s.title = first.name
            }
            s.state = "list"
            self.recordParse(s)
            self.askStage(s)
        }
    }

    /// 分享打开成功：记一条解析记录（历史记录页 + 网盘分区，以后点一下就能重新解析）
    private func recordParse(_ s: PanShare) {
        let linkId = s.linkId
        if linkId.isEmpty { return }
        let files = s.roots.filter { !$0.isDir }
        let dirs = s.roots.count - files.count
        let size = files.reduce(Int64(0)) { $0 + max(0, $1.size) }
        var bits: [String] = []
        if dirs > 0 { bits.append("\(dirs) 个文件夹") }
        if !files.isEmpty { bits.append("\(files.count) 个文件") }
        if size > 0 { bits.append(fmtSize(size)) }
        let info = bits.joined(separator: " · ")
        let pkey = "pan:\(s.provider):\(linkId)"
        let title = s.title
        let platform = s.providerName
        let url = s.shareUrl
        let count = s.roots.count
        DispatchQueue.global(qos: .utility).async { [weak self] in
            _ = PyBridge.shared.parseAdd(
                kind: "pan",
                pkey: pkey,
                title: title,
                platform: platform,
                uploader: "",
                url: url,
                info: info,
                count: count,
                size: size
            )
            Task { @MainActor in
                self?.vm?.afterParseRecorded()
            }
        }
    }

    private func closeShare(_ s: PanShare) {
        if s.reqId != 0 { PanEngine.shared.cancel(requestId: s.reqId) }
        if s.treeReqId != 0 { PanEngine.shared.cancel(requestId: s.treeReqId) }
        s.reqId = 0
        s.treeReqId = 0
        s.stageSeq += 1
        if !s.session.isEmpty {
            PanEngine.shared.call("closeShare", params: ["sessionId": s.session])
            s.session = ""
        }
    }

    func remove(_ s: PanShare) {
        closeShare(s)
        shares.removeAll { $0.id == s.id }
        vm?.onCardsEmptyCheck()
    }

    func clear() {
        shares.forEach { closeShare($0) }
        shares.removeAll()
    }

    // MARK: - Tri-state Tree & Lazy Directory Loading

    private func findNode(_ list: [PanNode], id: String) -> PanNode? {
        for n in list {
            if n.id == id { return n }
            if let hit = findNode(n.children, id: id) { return hit }
        }
        return nil
    }

    private func makeChild(parent: PanNode, entry: [String: Any]) -> PanNode {
        let child = PanNode(entry: entry, depth: parent.depth + 1, parent: parent)
        child.state = parent.restState
        child.restState = parent.restState
        return child
    }

    func toggle(_ n: PanNode, in share: PanShare? = nil) {
        let next: TriState = (n.state == .on) ? .off : .on
        setDown(n, next)
        updateUp(n.parent)
        if let share {
            share.touch()
            askStage(share)
        }
    }

    private func setDown(_ n: PanNode, _ st: TriState) {
        n.state = st
        n.restState = st
        for c in n.children {
            setDown(c, st)
        }
    }

    private func updateUp(_ node: PanNode?) {
        var cur = node
        while let p = cur {
            if p.children.isEmpty {
                cur = p.parent
                continue
            }
            let allOn = p.children.allSatisfy { $0.state == .on }
            let allOff = p.children.allSatisfy { $0.state == .off }
            if allOn { p.state = .on }
            else if allOff { p.state = .off }
            else { p.state = .indeterminate }
            cur = p.parent
        }
    }

    func expand(_ s: PanShare, _ n: PanNode) {
        guard n.isDir else { return }
        n.expanded.toggle()
        s.touch()
        if !n.expanded || n.loaded || n.loading || s.session.isEmpty { return }
        n.loading = true
        n.loadNote = ""
        _ = PanEngine.shared.call("listDir", params: ["sessionId": s.session, "dirId": n.id]) { [weak self, weak s, weak n] res, err in
            guard let self, let s, let n else { return }
            n.loading = false
            n.loadNote = ""
            if !err.isEmpty {
                n.expanded = false
                n.children = []
                if n.state == .indeterminate { n.state = n.restState }
                s.touch()
                self.vm?.toast("读取文件夹失败：\(err)")
                if err.contains("过期") { self.open(s) }
                return
            }
            n.loaded = true
            // 大文件夹先显示了第一页（见 onListProgress）：那些行原样留着（勾选、展开都不变），后面的接上
            let items: [[String: Any]] = (res as? [[String: Any]]) ?? []
            var old: [String: PanNode] = [:]
            for c in n.children where old[c.id] == nil { old[c.id] = c }
            n.children = items.map { (e: [String: Any]) -> PanNode in
                if let id = e["id"] as? String, let keep = old[id] { return keep }
                return self.makeChild(parent: n, entry: e)
            }
            if !old.isEmpty { self.updateUp(n) }
            if !s.q.isEmpty { self.openHits(s) }
            s.touch()
            self.askStage(s)
        }
    }

    func setAll(_ s: PanShare, _ on: Bool) {
        let st: TriState = on ? .on : .off
        if s.q.isEmpty {
            s.roots.forEach { setDown($0, st) }
        } else {
            matches(s).forEach {
                setDown($0, st)
                updateUp($0.parent)
            }
        }
        s.touch()
        askStage(s)
    }

    /// 勾选的文件各有多大（点开过的文件夹连里面的一起算），以及几个文件夹没读过、不知道里面多大
    func pickedSizes(_ s: PanShare) -> (sizes: [Int64], unknown: Int) {
        var sizes: [Int64] = []
        var unknown = 0
        func walk(_ list: [PanNode]) {
            for n in list {
                if n.state == .off { continue }
                if !n.isDir {
                    sizes.append(max(0, n.size))
                    continue
                }
                if !n.loaded { unknown += 1 }
                walk(n.children)
            }
        }
        walk(s.roots)
        return (sizes, unknown)
    }

    /// 问引擎：勾选的这些要不要先转存到自己网盘、空间够不够（文字由引擎写）。只是提醒，不挡下载。
    /// 连着勾好几个时只问最后一次；回来晚了的旧结果不要（stageSeq）
    func askStage(_ s: PanShare) {
        s.stageSeq += 1
        let seq = s.stageSeq
        guard s.state == "list", !s.session.isEmpty, PAN_STAGE_PROVIDERS.contains(s.provider), s.note.isEmpty else {
            s.stage = ""
            s.stageWarn = false
            s.stageLogin = false
            return
        }
        Task { @MainActor [weak self, weak s] in
            try? await Task.sleep(nanoseconds: 250_000_000)
            guard let self, let s, seq == s.stageSeq, !s.session.isEmpty else { return }
            let want = self.pickedSizes(s)
            _ = PanEngine.shared.call("stageNote", params: [
                "sessionId": s.session,
                "sizes": want.sizes,
                "folders": want.unknown,
            ]) { [weak s] res, _ in
                guard let s, seq == s.stageSeq else { return }
                let o = res as? [String: Any]
                s.stage = (o?["text"] as? String) ?? ""
                s.stageWarn = (o?["warn"] as? Bool) ?? false
                s.stageLogin = (o?["login"] as? Bool) ?? false
            }
        }
    }

    // MARK: - Tree Search

    func search(_ s: PanShare, text: String) {
        s.query = text
        if s.q.isEmpty {
            s.autoOpen.forEach { $0.expanded = false }
            s.autoOpen.removeAll()
            s.treeNote = ""
            return
        }
        var need: [String] = []
        collectUnloadedDirs(s.roots, out: &need)
        let pending = need.filter { !s.treeAsked.contains($0) }
        if !pending.isEmpty && s.treeReqId == 0 && !s.session.isEmpty {
            s.treeAsked.formUnion(pending)
            s.treeLoading = true
            s.treeNote = "正在读取文件夹…"
            s.treeReqId = PanEngine.shared.call("listTree", params: ["sessionId": s.session, "ids": pending]) { [weak self, weak s] res, err in
                guard let self, let s else { return }
                s.treeReqId = 0
                s.treeLoading = false
                if !err.isEmpty {
                    s.treeNote = "有的文件夹没读出来：\(err)"
                    return
                }
                let o = (res as? [String: Any]) ?? [:]
                let dirs = (o["dirs"] as? [String: [[String: Any]]]) ?? [:]
                self.fill(s.roots, dirs: dirs)
                let truncated = (o["truncated"] as? Bool) ?? false
                let failed = (o["failed"] as? Int) ?? 0
                if truncated { s.treeNote = "文件太多，只搜了前 2 万个" }
                else if failed > 0 { s.treeNote = "\(failed) 个文件夹没读出来" }
                else { s.treeNote = "" }
                if !s.q.isEmpty { self.openHits(s) }
                s.touch()
                self.askStage(s)
            }
        }
        openHits(s)
    }

    private func collectUnloadedDirs(_ list: [PanNode], out: inout [String]) {
        for n in list where n.isDir {
            if n.loaded || n.loading {
                collectUnloadedDirs(n.children, out: &out)
            } else {
                out.append(n.id)
            }
        }
    }

    private func fill(_ list: [PanNode], dirs: [String: [[String: Any]]]) {
        for n in list where n.isDir {
            if !n.loaded && !n.loading, let arr = dirs[n.id] {
                n.loaded = true
                n.children = arr.map { makeChild(parent: n, entry: $0) }
            }
            fill(n.children, dirs: dirs)
        }
    }

    private func openHits(_ s: PanShare) {
        let q = s.q
        @discardableResult
        func walk(_ list: [PanNode], showAll: Bool) -> Bool {
            var any = false
            for n in list {
                let hit = n.lname.contains(q)
                let inner = !n.children.isEmpty && walk(n.children, showAll: showAll || hit)
                if inner && !hit && !showAll && !n.expanded {
                    n.expanded = true
                    s.autoOpen.append(n)
                }
                if hit || inner { any = true }
            }
            return any
        }
        walk(s.roots, showAll: false)
    }

    func matches(_ s: PanShare) -> [PanNode] {
        let q = s.q
        guard !q.isEmpty else { return [] }
        var out: [PanNode] = []
        func walk(_ list: [PanNode]) {
            for n in list {
                if n.lname.contains(q) { out.append(n) }
                else if n.isDir { walk(n.children) }
            }
        }
        walk(s.roots)
        return out
    }

    func hitCount(_ s: PanShare) -> Int {
        let q = s.q
        guard !q.isEmpty else { return 0 }
        func count(_ list: [PanNode]) -> Int {
            list.reduce(0) { acc, n in
                acc + (n.lname.contains(q) ? 1 : 0) + count(n.children)
            }
        }
        return count(s.roots)
    }

    func selectOnly(_ s: PanShare) {
        let hits = matches(s)
        s.roots.forEach { setDown($0, .off) }
        hits.forEach {
            setDown($0, .on)
            updateUp($0.parent)
        }
        s.touch()
        askStage(s)
    }

    func picked(_ s: PanShare) -> [PanNode] {
        var out: [PanNode] = []
        func walk(_ list: [PanNode]) {
            for n in list {
                switch n.state {
                case .on: out.append(n)
                case .indeterminate: walk(n.children)
                case .off: break
                }
            }
        }
        walk(s.roots)
        return out
    }

    func visible(_ s: PanShare) -> [PanNode] {
        var out: [PanNode] = []
        let q = s.q
        if !q.isEmpty {
            var below = Set<ObjectIdentifier>()
            func mark(_ list: [PanNode]) -> Bool {
                var any = false
                for n in list {
                    let inner = !n.children.isEmpty && mark(n.children)
                    if inner { below.insert(ObjectIdentifier(n)) }
                    if inner || n.lname.contains(q) { any = true }
                }
                return any
            }
            _ = mark(s.roots)
            func walk(_ list: [PanNode], showAll: Bool) {
                for n in list {
                    let hit = n.lname.contains(q)
                    if !showAll && !hit && !below.contains(ObjectIdentifier(n)) { continue }
                    out.append(n)
                    if n.expanded { walk(n.children, showAll: showAll || hit) }
                }
            }
            walk(s.roots, showAll: false)
            return out
        }
        func walk(_ list: [PanNode]) {
            for n in list {
                out.append(n)
                if n.expanded { walk(n.children) }
            }
        }
        walk(s.roots)
        return out
    }

    // MARK: - Download

    func saveDir(for provider: String) -> URL {
        if provider == "torrent" {
            return StorageManager.torrentDownloadRootURL
        }
        return StorageManager.panDownloadRootURL.appendingPathComponent(PAN_PROVIDERS[provider] ?? provider, isDirectory: true)
    }

    func download(_ s: PanShare) {
        if s.adding || s.state != "list" { return }
        if visible(s).contains(where: { $0.loading && $0.state == .indeterminate }) {
            vm?.toast("文件夹还在读取，读完再点下载")
            return
        }
        let chosen = picked(s)
        if chosen.isEmpty {
            vm?.toast("还没有勾选要下载的文件")
            return
        }
        if !s.note.isEmpty {
            vm?.toast(s.note)
            return
        }
        let dirURL = saveDir(for: s.provider)
        do {
            try FileManager.default.createDirectory(at: dirURL, withIntermediateDirectories: true)
        } catch {
            vm?.toast("无法创建下载目录：\(error.localizedDescription)")
            return
        }

        s.adding = true
        s.addNote = "正在添加…"
        let title: String
        if s.provider == "torrent" {
            title = s.title.isEmpty ? chosen[0].name : s.title
        } else if chosen.count == 1 {
            title = chosen[0].name
        } else {
            title = "\(s.title.isEmpty ? chosen[0].name : s.title) 等 \(chosen.count) 项"
        }

        let entries = chosen.map { $0.entry }
        s.reqId = PanEngine.shared.call("addShareTasks", params: [
            "sessionId": s.session,
            "entries": entries,
            "saveDir": dirURL.path,
        ]) { [weak self, weak s] res, err in
            guard let self, let s else { return }
            s.reqId = 0
            s.adding = false
            s.addNote = ""
            if !err.isEmpty {
                if err.contains("过期") {
                    self.vm?.toast("解析结果过期了，已重新打开分享，请再点一次下载")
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
            let ids = added.compactMap { $0["id"] as? String }
            for item in added {
                let t = PanTask.from(item)
                if !t.id.isEmpty && PanEngine.shared.tasks[t.id] == nil {
                    PanEngine.shared.tasks[t.id] = t
                }
            }
            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
            let batch = PanBatch(
                id: self.newBatchId(),
                provider: s.provider,
                title: title,
                url: s.shareUrl,
                saveDir: dirURL.path,
                taskIds: ids,
                ts: nowMs,
                state: "active"
            )
            if self.vm?.cloud.wanted == true {
                self.vm?.cloud.flagBatch(batch.id)
            }
            self.addBatch(batch)
            s.batchIds.append(batch.id)
            BackgroundKeeper.shared.updateActiveState(hasActiveWork: true, keepAwake: true)
            if s.provider == "torrent" {
                self.vm?.toast("✓ 已开始下载：\(title)")
            } else {
                let suffix = errors.isEmpty ? "" : "（\(errors.count) 个没加进去）"
                self.vm?.toast("✓ 已开始下载 \(ids.count) 个文件\(suffix)")
            }
        }
    }

    // MARK: - Batches

    func stats(_ b: PanBatch) -> BatchStats {
        let ts = b.tasks()
        var size: Int64 = 0
        var dl: Int64 = 0
        var speed: Int64 = 0
        for t in ts {
            if t.size > 0 { size += t.size }
            dl += (t.status == "completed" && t.size > 0) ? t.size : max(0, t.downloaded)
            if t.status == "running" { speed += t.speed }
        }
        return BatchStats(
            total: ts.count,
            done: ts.filter { $0.status == "completed" }.count,
            failed: ts.filter { $0.status == "failed" }.count,
            running: ts.filter { $0.status == "running" }.count,
            queued: ts.filter { $0.status == "queued" }.count,
            paused: ts.filter { $0.status == "paused" }.count,
            size: size,
            downloaded: dl,
            speed: speed,
            verified: ts.filter { !$0.verified.isEmpty }.count,
            phase: ts.first(where: { $0.status == "running" && !$0.phase.isEmpty })?.phase ?? "",
            files: ts.reduce(0) { $0 + ($1.files > 0 ? $1.files : 1) },
            needLogin: ts.contains { $0.status == "failed" && $0.needLogin },
            retrying: ts.contains { $0.status == "failed" && $0.retryAt > 0 }
        )
    }

    func checkBatches() {
        let eng = PanEngine.shared
        guard eng.alive, eng.tasksLoaded else { return }
        vm?.tg.onTasks()
        var changed = false
        for idx in batches.indices.reversed() {
            guard batches[idx].state == "active" else { continue }
            let b = batches[idx]
            let st = stats(b)
            if st.total == 0 {
                batches.remove(at: idx)
                changed = true
                continue
            }
            if st.active > 0 || st.paused > 0 { continue }
            if st.done == st.total {
                batches[idx].state = "done"
                changed = true
                let what: String
                switch b.provider {
                case "telegram": what = "Telegram"
                case "torrent": what = "BT "
                default: what = "网盘"
                }
                vm?.toast("✓ \(what)下载完成：\(b.title)")
                BackgroundKeeper.shared.notifyDone(title: b.title, detail: "\(what) · 共 \(st.files) 个文件")
                vm?.cloud.batchFinished(batches[idx])
            } else if st.failed > 0 && warned[b.id] != st.failed {
                warned[b.id] = st.failed
                let msg = (st.total > 1 ? "\(st.failed) 个文件下载失败" : "下载失败")
                vm?.toast("\(b.title)：\(msg)，可以在「下载」页重试")
            }
        }
        if changed { saveBatches() }
        BackgroundKeeper.shared.updateActiveState(
            hasActiveWork: eng.activeCount > 0 || DownloadRepo.shared.activeCount > 0,
            keepAwake: eng.activeCount > 0 || DownloadRepo.shared.activeCount > 0
        )
    }

    private func ids(_ b: PanBatch, statuses: Set<String>) -> [String] {
        b.tasks().filter { statuses.contains($0.status) }.map { $0.id }
    }

    func pause(_ b: PanBatch) {
        _ = PanEngine.shared.call("pauseMany", params: ["ids": ids(b, statuses: ["running", "queued"])])
    }

    func resume(_ b: PanBatch) {
        _ = PanEngine.shared.call("resumeMany", params: ["ids": ids(b, statuses: ["paused", "failed"])])
        BackgroundKeeper.shared.updateActiveState(hasActiveWork: true, keepAwake: true)
    }

    func retryTask(_ t: PanTask) {
        _ = PanEngine.shared.call("resume", params: ["id": t.id])
        BackgroundKeeper.shared.updateActiveState(hasActiveWork: true, keepAwake: true)
    }

    func delete(_ b: PanBatch, deleteFiles: Bool) {
        let paths = deleteFiles ? b.tasks().compactMap { $0.filePath.isEmpty ? nil : $0.filePath } : []
        _ = PanEngine.shared.call("removeMany", params: ["ids": b.taskIds, "deleteFile": deleteFiles]) { [weak self] _, _ in
            Task { @MainActor in
                if !paths.isEmpty {
                    self?.vm?.tg.onFilesDeleted(paths)
                }
            }
        }
        batches.removeAll { $0.id == b.id }
        for s in shares {
            s.batchIds.removeAll { $0 == b.id }
        }
        saveBatches()
    }

    func clearFinished() {
        batches.filter { $0.state == "done" }.forEach { delete($0, deleteFiles: false) }
    }

    var anyActive: Bool {
        PanEngine.shared.activeCount > 0
    }

    // MARK: - Accounts, Browser OAuth & QR Login

    func refreshAccounts(check: Bool = false) {
        _ = PanEngine.shared.call("accounts") { [weak self] res, _ in
            guard let self, let arr = res as? [[String: Any]] else { return }
            self.accounts = arr.map { PanAccount.from($0) }
            if check {
                self.accounts.filter(\.loggedIn).forEach { self.checkAccount($0.provider) }
            }
        }
    }

    private func checkAccount(_ provider: String) {
        _ = PanEngine.shared.call("refreshAccount", params: ["provider": provider]) { [weak self] res, err in
            guard let self else { return }
            let got: PanAccount? = (err.isEmpty ? (res as? [String: Any]).map { PanAccount.from($0) } : nil)
            let was = self.accounts.first(where: { $0.provider == provider && $0.loggedIn })
            self.accounts = self.accounts.map { acc in
                guard acc.provider == provider, acc.loggedIn else { return acc }
                if let got { return got }
                var copy = acc
                copy.offline = true
                return copy
            }
            if let got, let was, was.expired != got.expired {
                self.recheckShares(provider: provider)
            }
        }
    }

    private func recheckShares(provider: String) {
        // 因为没登录而打不开的卡片：登录状态变了就重新打开
        shares.filter { $0.provider == provider && $0.state == "login" && $0.reqId == 0 }.forEach { open($0) }
        shares.filter { $0.provider == provider && $0.state == "list" && !$0.session.isEmpty }.forEach { s in
            _ = PanEngine.shared.call("downloadNote", params: ["sessionId": s.session]) { [weak self, weak s] res, err in
                guard let self, let s else { return }
                if !err.isEmpty { self.open(s) }
                else {
                    s.note = (res as? String) ?? ""      // 不为空表示暂时不能下载（如还没登录）
                    self.askStage(s)                       // 登录状态变了：转存提醒重新问
                }
            }
        }
    }

    func startLogin(_ provider: String) {
        guard PanEngine.shared.alive else {
            let err = PanEngine.shared.error
            vm?.toast(err.isEmpty ? "网盘解析组件还没启动好，请稍后再试" : err)
            return
        }
        let l = PanLogin(provider: provider)
        login = l
        requestQr(l)
    }

    func requestQr(_ l: PanLogin) {
        l.status = l.web ? "正在连接 \(l.name)…" : "正在获取二维码…"
        l.expired = false
        l.image = nil
        l.png = nil
        l.link = ""
        l.link2 = ""
        _ = PanEngine.shared.call("startQR", params: ["provider": l.provider]) { [weak l] res, err in
            guard let l else { return }
            guard err.isEmpty, let o = res as? [String: Any] else {
                l.status = (l.web ? "连不上：" : "获取二维码失败：") + err
                l.expired = true
                return
            }
            l.qrId = (o["id"] as? String) ?? ""
            l.hint = (o["hint"] as? String) ?? ""
            if l.web {
                l.link = (o["link"] as? String) ?? ""
                l.link2 = (o["link2"] as? String) ?? ""
                l.status = "等你在浏览器里授权…"
                return
            }
            let b64 = ((o["image"] as? String) ?? "").components(separatedBy: ",").last ?? ""
            if let data = Data(base64Encoded: b64, options: .ignoreUnknownCharacters),
               let img = UIImage(data: data) {
                l.png = data
                l.image = img
            }
            l.status = "等待扫码…"
        }
    }

    func openLogin(_ l: PanLogin, url urlStr: String) {
        guard let url = URL(string: urlStr) else {
            vm?.toast("无效的授权链接")
            return
        }
        BackgroundKeeper.shared.updateActiveState(hasActiveWork: true, keepAwake: true)
        UIApplication.shared.open(url, options: [:]) { [weak self] ok in
            if !ok {
                Task { @MainActor in
                    self?.vm?.toast("无法打开浏览器")
                }
            }
        }
    }

    func pollQr(_ l: PanLogin) {
        guard !l.qrId.isEmpty, !l.expired, login === l else { return }
        _ = PanEngine.shared.call("pollQR", params: ["provider": l.provider, "qrId": l.qrId]) { [weak self, weak l] res, err in
            guard let self, let l, self.login === l else { return }
            guard err.isEmpty, let o = res as? [String: Any] else {
                l.status = "查询失败：\(err)"
                return
            }
            switch (o["state"] as? String) ?? "" {
            case "waiting": l.status = l.web ? "等你在浏览器里授权…" : "等待扫码…"
            case "scanned": l.status = "已扫码，请在手机上确认登录"
            case "expired":
                l.status = l.web ? "等得太久，这次登录已经失效" : "二维码已过期"
                l.expired = true
            case "rejected":
                let msg = (o["message"] as? String) ?? ""
                l.status = !msg.isEmpty ? msg : (l.web ? "没有登录成功" : "已在手机上取消")
                l.expired = true
            case "confirmed":
                self.loggedIn(provider: l.provider, account: o["account"] as? [String: Any])
            default: break
            }
        }
    }

    func loginToken(provider: String, token: String) {
        _ = PanEngine.shared.call("loginToken", params: ["provider": provider, "token": token.trimmingCharacters(in: .whitespacesAndNewlines)]) { [weak self] res, err in
            if !err.isEmpty {
                self?.vm?.toast("登录失败：\(err)")
            } else {
                self?.loggedIn(provider: provider, account: res as? [String: Any])
            }
        }
    }

    private func loggedIn(provider: String, account: [String: Any]?) {
        login = nil
        let who = (account?["nickname"] as? String) ?? ""
        let vip = (account?["vip"] as? String) ?? ""
        let name = PAN_PROVIDERS[provider] ?? provider
        let whoPart = who.isEmpty ? "" : "：\(who)"
        let vipPart = vip.isEmpty ? "" : "（\(vip)）"
        vm?.toast("✓ 已登录\(name)\(whoPart)\(vipPart)")
        refreshAccounts()
        let again = PanEngine.shared.tasks.values
            .filter { $0.provider == provider && $0.status == "failed" && $0.needLogin }
            .map { $0.id }
        if !again.isEmpty {
            _ = PanEngine.shared.call("resumeMany", params: ["ids": again])
        }
        recheckShares(provider: provider)
    }

    func logout(_ provider: String) {
        _ = PanEngine.shared.call("logout", params: ["provider": provider]) { [weak self] _, _ in
            self?.refreshAccounts()
        }
    }

    // MARK: - Captcha

    private func makeCaptcha(_ o: [String: Any]) -> PanCaptcha {
        let b64 = ((o["image"] as? String) ?? "").components(separatedBy: ",").last ?? ""
        let img = Data(base64Encoded: b64, options: .ignoreUnknownCharacters).flatMap { UIImage(data: $0) }
        return PanCaptcha(
            id: (o["id"] as? String) ?? "",
            provider: (o["provider"] as? String) ?? "",
            prompt: (o["prompt"] as? String) ?? "",
            image: img
        )
    }

    private func fetchCaptcha() {
        guard captcha == nil else { return }
        _ = PanEngine.shared.call("pendingCaptchas") { [weak self] res, _ in
            guard let self, let arr = res as? [[String: Any]], let first = arr.first, self.captcha == nil else { return }
            self.captchaBusy = false
            self.captcha = self.makeCaptcha(first)
        }
    }

    func refreshCaptcha() {
        guard let c = captcha, !captchaBusy else { return }
        captchaBusy = true
        _ = PanEngine.shared.call("refreshCaptcha", params: ["id": c.id]) { [weak self] _, err in
            guard let self else { return }
            self.captchaBusy = false
            if !err.isEmpty {
                self.vm?.toast(err)
                return
            }
            self.captcha = nil
            self.fetchCaptcha()
        }
    }

    func answerCaptcha(_ code: String?) {
        guard let c = captcha else { return }
        captcha = nil
        captchaBusy = false
        let trimmed = code?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if trimmed.isEmpty {
            _ = PanEngine.shared.call("cancelCaptcha", params: ["id": c.id])
        } else {
            _ = PanEngine.shared.call("submitCaptcha", params: ["id": c.id, "code": trimmed])
        }
        fetchCaptcha()
    }

    // MARK: - Pan Engine Settings

    func setting(_ key: String, default defVal: Int = 0) -> Int {
        (PanEngine.shared.settings[key] as? NSNumber)?.intValue ?? defVal
    }

    func changeSetting(_ key: String, value: Int) {
        var st = PanEngine.shared.settings
        st[key] = value
        _ = PanEngine.shared.call("saveSettings", params: ["settings": st]) { [weak self] _, err in
            if !err.isEmpty { self?.vm?.toast("保存失败：\(err)") }
            self?.refreshSettings()
        }
    }

    func refreshSettings() {
        _ = PanEngine.shared.call("getSettings") { [weak self] res, _ in
            guard let o = res as? [String: Any] else { return }
            PanEngine.shared.updateSettings(o)
            self?.settingsVersion += 1
        }
    }
}
