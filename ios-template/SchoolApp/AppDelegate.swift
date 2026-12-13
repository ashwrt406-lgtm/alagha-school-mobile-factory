import BackgroundTasks
import UIKit
import UserNotifications

@main
class AppDelegate: UIResponder, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    var window: UIWindow?
    private weak var schoolVC: SchoolWebViewController?

    static var refreshTaskIdentifier: String {
        let bundleId = Bundle.main.bundleIdentifier ?? "iq.edu.alagha.school"
        return "\(bundleId).refresh"
    }

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        UNUserNotificationCenter.current().delegate = self

        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: Self.refreshTaskIdentifier,
            using: nil
        ) { [weak self] task in
            guard let refreshTask = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            self?.handleAppRefresh(task: refreshTask)
        }

        let win = UIWindow(frame: UIScreen.main.bounds)
        let vc = SchoolWebViewController()
        self.schoolVC = vc
        win.rootViewController = vc
        win.makeKeyAndVisible()
        self.window = win
        return true
    }

    func applicationDidEnterBackground(_ application: UIApplication) {
        scheduleAppRefresh()
    }

    func scheduleAppRefresh() {
        guard SchoolWebViewController.isBackgroundPushEnabled() else { return }
        let request = BGAppRefreshTaskRequest(identifier: Self.refreshTaskIdentifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            // ignore scheduling errors on simulator or when background refresh is disabled
        }
    }

    private func handleAppRefresh(task: BGAppRefreshTask) {
        scheduleAppRefresh()

        var finished = false
        task.expirationHandler = {
            if !finished {
                finished = true
                task.setTaskCompleted(success: false)
            }
        }

        SchoolWebViewController.pollBackgroundNotifications { success in
            if !finished {
                finished = true
                task.setTaskCompleted(success: success)
            }
        }
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        if #available(iOS 14.0, *) {
            completionHandler([.banner, .sound, .badge])
        } else {
            completionHandler([.alert, .sound, .badge])
        }
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        if let targetUrl = response.notification.request.content.userInfo["url"] as? String {
            DispatchQueue.main.async {
                self.schoolVC?.navigateToPathOrURL(targetUrl)
            }
        }
        completionHandler()
    }
}
