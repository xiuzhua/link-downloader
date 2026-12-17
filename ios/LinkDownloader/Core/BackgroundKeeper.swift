import Foundation
import UIKit
import UserNotifications

/// 负责切后台保活（beginBackgroundTask）、常亮控制和下载完成/失败的本地通知。
final class BackgroundKeeper {
    static let shared = BackgroundKeeper()

    private var bgTaskId: UIBackgroundTaskIdentifier = .invalid
    private let lock = NSLock()
    private var requestedNotifyPermission = false

    private init() {}

    func requestNotificationPermissionIfNeeded() {
        guard !requestedNotifyPermission else { return }
        requestedNotifyPermission = true
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    func updateActiveState(hasActiveWork: Bool, keepAwake: Bool = false) {
        DispatchQueue.main.async {
            UIApplication.shared.isIdleTimerDisabled = hasActiveWork && keepAwake
        }
        lock.lock()
        defer { lock.unlock() }
        if hasActiveWork && bgTaskId == .invalid {
            bgTaskId = UIApplication.shared.beginBackgroundTask(withName: "com.videodl.ios.download") { [weak self] in
                // 过期回调必须在返回前同步结束任务，否则系统会直接杀掉 App。
                self?.endBackgroundTask()
            }
        } else if !hasActiveWork && bgTaskId != .invalid {
            let id = bgTaskId
            bgTaskId = .invalid
            UIApplication.shared.endBackgroundTask(id)
        }
    }

    func endBackgroundTask() {
        lock.lock()
        let id = bgTaskId
        bgTaskId = .invalid
        lock.unlock()
        if id != .invalid {
            // endBackgroundTask 可在任意线程安全调用；这里同步结束，
            // 保证在过期回调里调用时，回调返回前任务已结束。
            UIApplication.shared.endBackgroundTask(id)
        }
    }

    /// 申请一段独立的后台时间（不影响下载保活那一个），返回的闭包用来结束它，可重复调用、只会结束一次。
    func beginTemporaryTask(name: String) -> () -> Void {
        let box = TemporaryTaskBox()
        let id = UIApplication.shared.beginBackgroundTask(withName: name) {
            box.end()
        }
        box.set(id)
        return { box.end() }
    }

    func notifyDone(title: String, detail: String) {
        postNotification(id: "dl_done_\(UUID().uuidString)", title: "下载完成：\(title)", body: detail)
    }

    func notifyFailed(title: String, error: String) {
        postNotification(id: "dl_fail_\(UUID().uuidString)", title: "下载失败：\(title)", body: error)
    }

    private func postNotification(id: String, title: String, body: String) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        let req = UNNotificationRequest(identifier: id, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req, withCompletionHandler: nil)
    }
}

/// 线程安全地持有一个临时后台任务 id，保证只结束一次。
private final class TemporaryTaskBox {
    private let lock = NSLock()
    private var id: UIBackgroundTaskIdentifier = .invalid
    private var ended = false

    func set(_ newId: UIBackgroundTaskIdentifier) {
        lock.lock()
        if ended {
            lock.unlock()
            if newId != .invalid { UIApplication.shared.endBackgroundTask(newId) }
            return
        }
        id = newId
        lock.unlock()
    }

    func end() {
        lock.lock()
        let cur = id
        id = .invalid
        ended = true
        lock.unlock()
        if cur != .invalid { UIApplication.shared.endBackgroundTask(cur) }
    }
}
