import UIKit
import Shared

/// The iOS app: one window showing the shared Compose UI (see IosApp.kt).
///
/// The window belongs to `SceneDelegate`: built against the iOS 27 SDK, an app
/// without scene lifecycle traps in UIKit before it draws anything.
class AppDelegate: UIResponder, UIApplicationDelegate {
}

class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?

    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = IosAppKt.MainViewController()
        window.makeKeyAndVisible()
        self.window = window
    }
}
