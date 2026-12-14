import UIKit
import UserNotifications
import WebKit

final class SchoolWebViewController: UIViewController, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler {
    private var webView: WKWebView!
    private let splashOverlay = UIView()
    private let errorOverlay = UIView()
    private var firstLoadDone = false
    private var pollTimer: Timer?

    private let prefs = UserDefaults.standard
    private static let kPushEnabled = "alagha_ios_push_enabled"
    private static let kPollUrl = "alagha_ios_push_poll_url"
    private static let kPollToken = "alagha_ios_push_poll_token"
    private static let kSchoolSlug = "alagha_ios_push_slug"
    private static let kLastEventId = "alagha_ios_push_last_id"
    private static let kDeviceId = "alagha_ios_push_device_id"

    static func isBackgroundPushEnabled() -> Bool {
        let p = UserDefaults.standard
        return p.bool(forKey: kPushEnabled)
            && !(p.string(forKey: kPollUrl) ?? "").isEmpty
            && !(p.string(forKey: kPollToken) ?? "").isEmpty
    }

    private static func postSystemNotification(title: String, body: String, url: String, tag: String) {
        let content = UNMutableNotificationContent()
        content.title = title.isEmpty ? SchoolConfig.schoolName : title
        content.body = body.isEmpty ? "لديك إشعار جديد من \(SchoolConfig.schoolName)" : body
        content.sound = .default
        content.userInfo = ["url": url]

        let identifier = tag.isEmpty ? UUID().uuidString : tag
        let request = UNNotificationRequest(identifier: identifier, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request, withCompletionHandler: nil)
    }

    static func pollBackgroundNotifications(completion: ((Bool) -> Void)? = nil) {
        let p = UserDefaults.standard
        guard p.bool(forKey: kPushEnabled),
              let pollUrlStr = p.string(forKey: kPollUrl), !pollUrlStr.isEmpty,
              let token = p.string(forKey: kPollToken), !token.isEmpty else {
            completion?(true)
            return
        }
        let slug = p.string(forKey: kSchoolSlug) ?? SchoolConfig.schoolSlug
        let lastId = p.integer(forKey: kLastEventId)
        let sep = pollUrlStr.contains("?") ? "&" : "?"
        guard let url = URL(string: "\(pollUrlStr)\(sep)after=\(lastId)") else {
            completion?(false)
            return
        }

        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
        req.httpMethod = "GET"
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue(slug, forHTTPHeaderField: "X-School-Slug")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.setValue("AlaghaNativeApp/3.1 (iOS)", forHTTPHeaderField: "User-Agent")

        URLSession.shared.dataTask(with: req) { data, response, _ in
            guard let http = response as? HTTPURLResponse else {
                completion?(false)
                return
            }
            if http.statusCode == 401 {
                p.set(false, forKey: kPushEnabled)
                p.removeObject(forKey: kPollToken)
                completion?(true)
                return
            }
            guard http.statusCode >= 200 && http.statusCode < 300, let data = data else {
                completion?(false)
                return
            }
            guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  (json["ok"] as? Bool) == true else {
                completion?(false)
                return
            }

            if let nextLastId = json["lastId"] as? Int, nextLastId > lastId {
                p.set(nextLastId, forKey: kLastEventId)
            }
            if let items = json["items"] as? [[String: Any]] {
                for item in items {
                    let title = (item["title"] as? String) ?? SchoolConfig.schoolName
                    let body = (item["body"] as? String) ?? ""
                    let targetUrl = (item["url"] as? String) ?? SchoolConfig.schoolURL
                    let tag = (item["tag"] as? String) ?? "alagha-item-\(item["id"] ?? 0)"
                    postSystemNotification(title: title, body: body, url: targetUrl, tag: tag)
                }
            }
            completion?(true)
        }.resume()
    }

    private lazy var primaryColor = UIColor(hex: SchoolConfig.primaryHex, fallback: UIColor(red: 0.06, green: 0.54, blue: 0.42, alpha: 1))
    private lazy var softTintColor = UIColor(hex: SchoolConfig.softTintHex, fallback: UIColor(red: 0.92, green: 0.97, blue: 0.95, alpha: 1))

    override var preferredStatusBarStyle: UIStatusBarStyle {
        return .darkContent
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = softTintColor
        view.semanticContentAttribute = .forceRightToLeft

        setupWebView()
        setupErrorOverlay()
        setupSplashOverlay()
        loadSchoolURL()
        refreshPermissionAndStartPolling()

        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleAppBecameActive),
            name: UIApplication.didBecomeActiveNotification,
            object: nil
        )
    }

    deinit {
        pollTimer?.invalidate()
        NotificationCenter.default.removeObserver(self)
    }

    @objc private func handleAppBecameActive() {
        refreshPermissionAndStartPolling()
        pollServerOnce()
        webView?.evaluateJavaScript(
            "window.dispatchEvent(new CustomEvent('alagha-native-app-resumed'));",
            completionHandler: nil
        )
    }

    private func getOrCreateDeviceId() -> String {
        if let existing = prefs.string(forKey: Self.kDeviceId), existing.count >= 8 {
            return existing
        }
        let created = UUID().uuidString
        prefs.set(created, forKey: Self.kDeviceId)
        return created
    }

    private func setupWebView() {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .default()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        config.applicationNameForUserAgent = "AlaghaNativeApp/3.1 (iOS)"

        let deviceId = getOrCreateDeviceId()
        let isReg = prefs.bool(forKey: Self.kPushEnabled)
        let bundleVerStr = (Bundle.main.infoDictionary?["CFBundleVersion"] as? String) ?? "1"
        let bundleVerCode = Int(bundleVerStr) ?? 1
        let initJs = """
        window.__alaghaIosPushState = {
          platform: 'ios',
          deviceId: '\(deviceId)',
          hasPermission: false,
          isRegistered: \(isReg ? "true" : "false"),
          supportsLiveCacheReload: true,
          nativeVersionCode: \(bundleVerCode)
        };
        """
        let userScript = WKUserScript(source: initJs, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        config.userContentController.addUserScript(userScript)
        config.userContentController.add(self, name: "alaghaPush")

        webView = WKWebView(frame: .zero, configuration: config)
        webView.translatesAutoresizingMaskIntoConstraints = false
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.backgroundColor = UIColor(hex: "#F7FAF8", fallback: .white)
        webView.scrollView.bounces = true
        webView.scrollView.contentInsetAdjustmentBehavior = .automatic

        view.addSubview(webView)
        NSLayoutConstraint.activate([
            webView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            webView.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ])
    }

    private func refreshPermissionAndStartPolling() {
        UNUserNotificationCenter.current().getNotificationSettings { [weak self] settings in
            guard let self = self else { return }
            let granted = settings.authorizationStatus == .authorized || settings.authorizationStatus == .provisional
            DispatchQueue.main.async {
                self.syncJsPushState(hasPermission: granted)
                if granted && self.prefs.bool(forKey: Self.kPushEnabled) {
                    self.startPollTimer()
                }
            }
        }
    }

    private func syncJsPushState(hasPermission: Bool) {
        let isReg = prefs.bool(forKey: Self.kPushEnabled)
        let js = """
        if (window.__alaghaIosPushState) {
          window.__alaghaIosPushState.hasPermission = \(hasPermission ? "true" : "false");
          window.__alaghaIosPushState.isRegistered = \(isReg ? "true" : "false");
        }
        """
        webView?.evaluateJavaScript(js, completionHandler: nil)
    }

    private func deliverJsPushCallback(granted: Bool, denied: Bool) {
        DispatchQueue.main.async {
            self.syncJsPushState(hasPermission: granted)
            let js = "window.__alaghaNativePushCallback && window.__alaghaNativePushCallback({ok:\(granted ? "true" : "false"),granted:\(granted ? "true" : "false"),denied:\(denied ? "true" : "false")});"
            self.webView?.evaluateJavaScript(js, completionHandler: nil)
        }
    }

    private func startPollTimer() {
        pollTimer?.invalidate()
        pollTimer = Timer.scheduledTimer(withTimeInterval: 60.0, repeats: true) { [weak self] _ in
            self?.pollServerOnce()
        }
    }

    private func stopPollTimer() {
        pollTimer?.invalidate()
        pollTimer = nil
    }

    private func saveRegistration(pollUrl: String, schoolSlug: String, pollToken: String, lastEventId: Int) {
        let prevToken = prefs.string(forKey: Self.kPollToken) ?? ""
        let prevLastId = prefs.integer(forKey: Self.kLastEventId)
        let nextLastId = (pollToken == prevToken) ? max(prevLastId, lastEventId) : max(0, lastEventId)
        prefs.set(true, forKey: Self.kPushEnabled)
        prefs.set(pollUrl, forKey: Self.kPollUrl)
        prefs.set(schoolSlug, forKey: Self.kSchoolSlug)
        prefs.set(pollToken, forKey: Self.kPollToken)
        prefs.set(nextLastId, forKey: Self.kLastEventId)
        startPollTimer()
        if let delegate = UIApplication.shared.delegate as? AppDelegate {
            delegate.scheduleAppRefresh()
        }
    }

    private func postLocalNotification(title: String, body: String, url: String, tag: String) {
        Self.postSystemNotification(title: title, body: body, url: url, tag: tag)
    }

    private func pollServerOnce() {
        Self.pollBackgroundNotifications { [weak self] _ in
            guard let self = self else { return }
            if !Self.isBackgroundPushEnabled() {
                DispatchQueue.main.async { self.stopPollTimer() }
            }
        }
    }

    private func makeFreshRequest(url: URL) -> URLRequest {
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        req.setValue("no-cache, no-store, must-revalidate", forHTTPHeaderField: "Cache-Control")
        req.setValue("no-cache", forHTTPHeaderField: "Pragma")
        return req
    }

    private func resolveAllowedSchoolURL(_ rawTarget: String?) -> URL? {
        let trimmed = (rawTarget ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasPrefix("/") {
            return URL(string: "https://\(SchoolConfig.schoolHost)\(trimmed)")
        }
        if let candidate = URL(string: trimmed),
           let scheme = candidate.scheme?.lowercased(),
           (scheme == "https" || scheme == "http"),
           (candidate.host ?? "").lowercased() == SchoolConfig.schoolHost.lowercased() {
            return candidate
        }
        return URL(string: SchoolConfig.schoolURL)
    }

    private func clearHttpCacheOnly(completion: (() -> Void)? = nil) {
        // Clears HTTP/fetch caches ONLY; preserves Cookies, LocalStorage, SessionStorage, and user login
        let cacheTypes: Set<String> = [
            WKWebsiteDataTypeDiskCache,
            WKWebsiteDataTypeMemoryCache,
            WKWebsiteDataTypeFetchCache
        ]
        WKWebsiteDataStore.default().removeData(ofTypes: cacheTypes, modifiedSince: .distantPast) {
            DispatchQueue.main.async {
                completion?()
            }
        }
    }

    func navigateToPathOrURL(_ rawTarget: String) {
        guard let url = resolveAllowedSchoolURL(rawTarget) else { return }
        webView?.load(makeFreshRequest(url: url))
    }

    // MARK: - WKScriptMessageHandler

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.name == "alaghaPush", let body = message.body as? [String: Any] else { return }
        let action = (body["action"] as? String) ?? ""

        switch action {
        case "requestPermissionAndEnable":
            let pollUrl = (body["pollUrl"] as? String) ?? ""
            let schoolSlug = (body["schoolSlug"] as? String) ?? SchoolConfig.schoolSlug
            let pollToken = (body["pollToken"] as? String) ?? ""
            let lastEventId = (body["lastEventId"] as? Int) ?? 0

            UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { [weak self] granted, _ in
                guard let self = self else { return }
                if granted {
                    DispatchQueue.main.async {
                        self.saveRegistration(pollUrl: pollUrl, schoolSlug: schoolSlug, pollToken: pollToken, lastEventId: lastEventId)
                        self.postLocalNotification(
                            title: "تم تفعيل إشعارات \(SchoolConfig.schoolName) ✓",
                            body: "ستصلك إشعارات الرسائل والتبليغات والواجبات والدرجات تلقائياً.",
                            url: SchoolConfig.schoolURL,
                            tag: "alagha-push-enabled"
                        )
                        self.deliverJsPushCallback(granted: true, denied: false)
                    }
                } else {
                    self.deliverJsPushCallback(granted: false, denied: true)
                }
            }

        case "syncRegistration":
            let pollUrl = (body["pollUrl"] as? String) ?? ""
            let schoolSlug = (body["schoolSlug"] as? String) ?? SchoolConfig.schoolSlug
            let pollToken = (body["pollToken"] as? String) ?? ""
            let lastEventId = (body["lastEventId"] as? Int) ?? 0
            UNUserNotificationCenter.current().getNotificationSettings { [weak self] settings in
                guard let self = self else { return }
                let granted = settings.authorizationStatus == .authorized || settings.authorizationStatus == .provisional
                if granted {
                    DispatchQueue.main.async {
                        self.saveRegistration(pollUrl: pollUrl, schoolSlug: schoolSlug, pollToken: pollToken, lastEventId: lastEventId)
                        self.syncJsPushState(hasPermission: true)
                    }
                }
            }

        case "disablePush":
            prefs.set(false, forKey: Self.kPushEnabled)
            prefs.removeObject(forKey: Self.kPollToken)
            stopPollTimer()
            webView?.evaluateJavaScript("if (window.__alaghaIosPushState) { window.__alaghaIosPushState.isRegistered = false; }", completionHandler: nil)

        case "showNotification":
            let title = (body["title"] as? String) ?? SchoolConfig.schoolName
            let msgBody = (body["body"] as? String) ?? ""
            let url = (body["url"] as? String) ?? SchoolConfig.schoolURL
            let tag = (body["tag"] as? String) ?? "alagha-alert"
            postLocalNotification(title: title, body: msgBody, url: url, tag: tag)

        case "openSettings":
            if let settingsUrl = URL(string: UIApplication.openSettingsURLString) {
                UIApplication.shared.open(settingsUrl, options: [:], completionHandler: nil)
            }

        case "clearWebCache":
            clearHttpCacheOnly()

        case "reloadFresh":
            let targetUrlStr = body["url"] as? String
            clearHttpCacheOnly { [weak self] in
                guard let self = self, let url = self.resolveAllowedSchoolURL(targetUrlStr) else { return }
                self.webView?.load(self.makeFreshRequest(url: url))
            }

        default:
            break
        }
    }

    private func setupSplashOverlay() {
        splashOverlay.translatesAutoresizingMaskIntoConstraints = false
        splashOverlay.backgroundColor = softTintColor

        let stack = UIStackView()
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false

        let logoView = UIImageView(image: UIImage(named: "LaunchLogo"))
        logoView.contentMode = .scaleAspectFill
        logoView.clipsToBounds = true
        logoView.layer.cornerRadius = 56
        logoView.layer.borderWidth = 3
        logoView.layer.borderColor = UIColor.white.cgColor
        logoView.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            logoView.widthAnchor.constraint(equalToConstant: 112),
            logoView.heightAnchor.constraint(equalToConstant: 112)
        ])

        let titleLabel = UILabel()
        titleLabel.text = SchoolConfig.schoolName
        titleLabel.font = UIFont.boldSystemFont(ofSize: 20)
        titleLabel.textColor = UIColor(hex: "#12372C", fallback: .darkText)
        titleLabel.textAlignment = .center
        titleLabel.numberOfLines = 2

        let spinner = UIActivityIndicatorView(style: .medium)
        spinner.color = primaryColor
        spinner.startAnimating()

        stack.addArrangedSubview(logoView)
        stack.addArrangedSubview(titleLabel)
        stack.addArrangedSubview(spinner)

        splashOverlay.addSubview(stack)
        view.addSubview(splashOverlay)

        NSLayoutConstraint.activate([
            splashOverlay.topAnchor.constraint(equalTo: view.topAnchor),
            splashOverlay.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            splashOverlay.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            splashOverlay.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            stack.centerXAnchor.constraint(equalTo: splashOverlay.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: splashOverlay.centerYAnchor),
            stack.leadingAnchor.constraint(greaterThanOrEqualTo: splashOverlay.leadingAnchor, constant: 24),
            stack.trailingAnchor.constraint(lessThanOrEqualTo: splashOverlay.trailingAnchor, constant: -24)
        ])
    }

    private func setupErrorOverlay() {
        errorOverlay.translatesAutoresizingMaskIntoConstraints = false
        errorOverlay.backgroundColor = UIColor(hex: "#F7FAF8", fallback: .white)
        errorOverlay.isHidden = true

        let stack = UIStackView()
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 12
        stack.translatesAutoresizingMaskIntoConstraints = false

        let heading = UILabel()
        heading.text = "تعذر الاتصال بالإنترنت"
        heading.font = UIFont.boldSystemFont(ofSize: 19)
        heading.textColor = UIColor(hex: "#1E293B", fallback: .darkText)
        heading.textAlignment = .center

        let desc = UILabel()
        desc.text = "يرجى التحقق من اتصال الهاتف بالإنترنت ثم إعادة المحاولة لفتح تطبيق \(SchoolConfig.schoolName)"
        desc.font = UIFont.systemFont(ofSize: 14)
        desc.textColor = UIColor(hex: "#64748B", fallback: .secondaryLabel)
        desc.textAlignment = .center
        desc.numberOfLines = 0

        let retryBtn = UIButton(type: .system)
        retryBtn.setTitle("إعادة المحاولة", for: .normal)
        retryBtn.setTitleColor(.white, for: .normal)
        retryBtn.titleLabel?.font = UIFont.boldSystemFont(ofSize: 15)
        retryBtn.backgroundColor = primaryColor
        retryBtn.layer.cornerRadius = 14
        retryBtn.contentEdgeInsets = UIEdgeInsets(top: 12, left: 28, bottom: 12, right: 28)
        retryBtn.addTarget(self, action: #selector(handleRetry), for: .touchUpInside)

        stack.addArrangedSubview(heading)
        stack.addArrangedSubview(desc)
        stack.addArrangedSubview(retryBtn)

        errorOverlay.addSubview(stack)
        view.addSubview(errorOverlay)

        NSLayoutConstraint.activate([
            errorOverlay.topAnchor.constraint(equalTo: view.topAnchor),
            errorOverlay.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            errorOverlay.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            errorOverlay.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            stack.centerXAnchor.constraint(equalTo: errorOverlay.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: errorOverlay.centerYAnchor),
            stack.leadingAnchor.constraint(equalTo: errorOverlay.leadingAnchor, constant: 28),
            stack.trailingAnchor.constraint(equalTo: errorOverlay.trailingAnchor, constant: -28)
        ])
    }

    @objc private func handleRetry() {
        errorOverlay.isHidden = true
        clearHttpCacheOnly { [weak self] in
            self?.loadSchoolURL()
        }
    }

    private func loadSchoolURL() {
        guard let url = URL(string: SchoolConfig.schoolURL) else { return }
        webView.load(makeFreshRequest(url: url))
    }

    private func hideSplash() {
        guard !splashOverlay.isHidden else { return }
        UIView.animate(withDuration: 0.25, animations: {
            self.splashOverlay.alpha = 0
        }, completion: { _ in
            self.splashOverlay.isHidden = true
        })
    }

    // MARK: - WKNavigationDelegate

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        if !firstLoadDone {
            firstLoadDone = true
            hideSplash()
        }
        errorOverlay.isHidden = true
        refreshPermissionAndStartPolling()
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        let nsErr = error as NSError
        if nsErr.code == NSURLErrorCancelled { return }
        hideSplash()
        errorOverlay.isHidden = false
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard let url = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        let scheme = (url.scheme ?? "").lowercased()
        let host = (url.host ?? "").lowercased()

        if (scheme == "https" || scheme == "http") && host == SchoolConfig.schoolHost.lowercased() {
            decisionHandler(.allow)
            return
        }
        if scheme == "about" || scheme == "blob" || scheme == "data" {
            decisionHandler(.allow)
            return
        }
        UIApplication.shared.open(url, options: [:], completionHandler: nil)
        decisionHandler(.cancel)
    }

    // MARK: - WKUIDelegate

    func webView(
        _ webView: WKWebView,
        createWebViewWith configuration: WKWebViewConfiguration,
        for navigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures
    ) -> WKWebView? {
        if let url = navigationAction.request.url {
            if (url.host ?? "").lowercased() == SchoolConfig.schoolHost.lowercased() {
                webView.load(navigationAction.request)
            } else {
                UIApplication.shared.open(url, options: [:], completionHandler: nil)
            }
        }
        return nil
    }

    @available(iOS 15.0, *)
    func webView(
        _ webView: WKWebView,
        requestMediaCapturePermissionFor origin: WKSecurityOrigin,
        initiatedByFrame frame: WKFrameInfo,
        type: WKMediaCaptureType,
        decisionHandler: @escaping (WKPermissionDecision) -> Void
    ) {
        if origin.host.lowercased() == SchoolConfig.schoolHost.lowercased() {
            decisionHandler(.grant)
        } else {
            decisionHandler(.prompt)
        }
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptAlertPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping () -> Void
    ) {
        let alert = UIAlertController(title: SchoolConfig.schoolName, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "حسناً", style: .default) { _ in completionHandler() })
        present(alert, animated: true)
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptConfirmPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping (Bool) -> Void
    ) {
        let alert = UIAlertController(title: SchoolConfig.schoolName, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "إلغاء", style: .cancel) { _ in completionHandler(false) })
        alert.addAction(UIAlertAction(title: "موافق", style: .default) { _ in completionHandler(true) })
        present(alert, animated: true)
    }
}

private extension UIColor {
    convenience init(hex: String, fallback: UIColor) {
        let cleaned = hex.trimmingCharacters(in: CharacterSet.alphanumerics.inverted)
        guard cleaned.count == 6, let val = UInt64(cleaned, radix: 16) else {
            var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 1
            fallback.getRed(&r, green: &g, blue: &b, alpha: &a)
            self.init(red: r, green: g, blue: b, alpha: a)
            return
        }
        self.init(
            red: CGFloat((val >> 16) & 0xFF) / 255.0,
            green: CGFloat((val >> 8) & 0xFF) / 255.0,
            blue: CGFloat(val & 0xFF) / 255.0,
            alpha: 1.0
        )
    }
}
