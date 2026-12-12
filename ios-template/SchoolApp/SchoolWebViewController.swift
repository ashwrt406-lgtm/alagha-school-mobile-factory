import UIKit
import WebKit

final class SchoolWebViewController: UIViewController, WKNavigationDelegate, WKUIDelegate {
    private var webView: WKWebView!
    private let splashOverlay = UIView()
    private let errorOverlay = UIView()
    private var firstLoadDone = false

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
    }

    private func setupWebView() {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .default()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        config.applicationNameForUserAgent = "AlaghaNativeApp/1.0 (iOS)"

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
        loadSchoolURL()
    }

    private func loadSchoolURL() {
        guard let url = URL(string: SchoolConfig.schoolURL) else { return }
        webView.load(URLRequest(url: url))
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
