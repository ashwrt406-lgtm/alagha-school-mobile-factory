import UIKit
import UserNotifications

@main
class AppDelegate: UIResponder, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    var window: UIWindow?
    private weak var schoolVC: SchoolWebViewController?

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        UNUserNotificationCenter.current().delegate = self

        let win = UIWindow(frame: UIScreen.main.bounds)
        let vc = SchoolWebViewController()
        self.schoolVC = vc
        win.rootViewController = vc
        win.makeKeyAndVisible()
        self.window = win
        return true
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
