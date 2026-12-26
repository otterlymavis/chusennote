#if STANDALONE
import BackgroundTasks
import SwiftUI
import UserNotifications

/// Entry point of the standalone app: the same screens as the server-backed
/// app, answered by `LocalBackend` on this device.
@main
struct StandaloneApp: App {
    @UIApplicationDelegateAdaptor(StandaloneAppDelegate.self) private var appDelegate
    @State private var store = ChusennoteStore(localBackend: LocalBackend.shared)

    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView(store: store)
        }
        .onChange(of: scenePhase) { _, phase in
            guard phase == .active else { return }
            Task { await checkIfStale() }
        }
    }

    /// iOS runs background refresh when it chooses, so also check on open
    /// when the last check is more than a few hours old.
    @MainActor
    private func checkIfStale() async {
        guard !store.isRunningChecks, await LocalBackend.shared.needsCheck() else { return }
        await store.runEventWatches()
        await store.runArtistWatches()
    }
}

final class StandaloneAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        BackgroundChecks.register()
        BackgroundChecks.schedule()
        return true
    }

    func applicationDidEnterBackground(_ application: UIApplication) {
        BackgroundChecks.schedule()
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .sound])
    }
}

/// Re-checks watches while the app is closed, when iOS grants background time.
/// iOS decides how often this runs (typically a few times a day at most).
enum BackgroundChecks {
    static let identifier = "com.chusennote.local.refresh"

    static func register() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier, using: nil) { task in
            guard let refresh = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            handle(refresh)
        }
    }

    static func schedule() {
        let request = BGAppRefreshTaskRequest(identifier: identifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 6 * 60 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    private static func handle(_ task: BGAppRefreshTask) {
        schedule()
        let work = Task {
            await LocalBackend.shared.runBackgroundCheck()
            task.setTaskCompleted(success: !Task.isCancelled)
        }
        task.expirationHandler = { work.cancel() }
    }
}

enum PushNotifications {
    /// Asks for permission to show local reminder notifications.
    @MainActor
    static func requestAuthorization(completion: (() -> Void)? = nil) {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in
            DispatchQueue.main.async {
                completion?()
                Task { await LocalBackend.shared.rescheduleReminders() }
            }
        }
    }
}

/// The standalone app registers no push device with any server; these keep
/// the shared store's account/push calls compiling as no-ops.
actor DeviceRegistration {
    static let shared = DeviceRegistration()
    static let firebaseMessagingConfigured = false

    func registerSavedTokenIfPossible() {}
    func pauseForAccountTransition() async {}
    func resumeAfterAccountTransition() {}
    func resumeAfterAccountDeletion() {}
}
#endif
