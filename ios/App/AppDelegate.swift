import UIKit

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    func application(_ application: UIApplication, configurationForConnecting connectingSceneSession: UISceneSession,
                     options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        guard connectingSceneSession.role == .windowApplication else {
            return UISceneConfiguration(name: nil, sessionRole: connectingSceneSession.role)
        }
        let configuration = UISceneConfiguration(name: "Receiver", sessionRole: connectingSceneSession.role)
        configuration.delegateClass = SceneDelegate.self
        return configuration
    }
}

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private weak var rootReceiver: ReceiverViewController?
    private static weak var activeReceiver: ReceiverViewController?

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        guard session.role == .windowApplication,
              let scene = scene as? UIWindowScene else { return }
        if SceneDelegate.activeReceiver != nil {
            return
        }
        let window = UIWindow(windowScene: scene)
        window.tintColor = SiqiStyle.accent
        let receiver = ReceiverViewController()
        self.rootReceiver = receiver
        SceneDelegate.activeReceiver = receiver
        let navigation = UINavigationController(rootViewController: receiver)
        navigation.setNavigationBarHidden(true, animated: false)
        window.rootViewController = navigation
        window.makeKeyAndVisible()
        self.window = window

        if let url = connectionOptions.urlContexts.first?.url {
            DispatchQueue.main.async { [weak receiver] in
                receiver?.handleIncomingURL(url)
            }
        }
    }

    func scene(_ scene: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        guard let url = URLContexts.first?.url else { return }
        DispatchQueue.main.async { [weak self] in
            self?.rootReceiver?.handleIncomingURL(url)
        }
    }
}
