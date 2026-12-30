import SwiftUI
import Capacitor
#if DEBUG
import WebKit

private final class TestViewController: CAPBridgeViewController {
    override func didReceiveMemoryWarning() {
        super.didReceiveMemoryWarning()
        bridge?.triggerWindowJSEvent(eventName: "downloaderMemoryPressure")
    }

    override func webViewConfiguration(for instanceConfiguration: InstanceConfiguration) -> WKWebViewConfiguration {
        let config = super.webViewConfiguration(for: instanceConfiguration)
        config.applicationNameForUserAgent = "DownloaderE2E"
        return config
    }
}
#endif

public struct CapacitorView: UIViewControllerRepresentable {
    public func makeUIViewController(context: Context) -> CAPBridgeViewController {
        #if DEBUG
        let args = ProcessInfo.processInfo.arguments
        if let index = args.firstIndex(of: "-downloaderE2E"), args.dropFirst(index + 1).first == "enabled" {
            return TestViewController()
        }
        #endif
        return CAPBridgeViewController()
    }

    public func updateUIViewController(_ vc: CAPBridgeViewController, context: Context) {}
}
