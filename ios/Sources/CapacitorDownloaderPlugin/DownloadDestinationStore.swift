import Foundation

final class DownloadDestinationStore {
    static let shared = DownloadDestinationStore()

    static let userDefaultsKey = "CapacitorDownloaderDestinations"

    private let defaults: UserDefaults
    private let lock = NSLock()

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    func setDestination(_ destination: String, for id: String) {
        lock.lock()
        defer { lock.unlock() }
        var map = destinationsMapUnlocked()
        map[id] = destination
        defaults.set(map, forKey: Self.userDefaultsKey)
    }

    func takeDestination(for id: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        var map = destinationsMapUnlocked()
        guard let destination = map.removeValue(forKey: id) else {
            return nil
        }
        defaults.set(map, forKey: Self.userDefaultsKey)
        return destination
    }

    func removeDestination(for id: String) {
        lock.lock()
        defer { lock.unlock() }
        var map = destinationsMapUnlocked()
        guard map.removeValue(forKey: id) != nil else {
            return
        }
        defaults.set(map, forKey: Self.userDefaultsKey)
    }

    private func destinationsMapUnlocked() -> [String: String] {
        defaults.dictionary(forKey: Self.userDefaultsKey) as? [String: String] ?? [:]
    }
}
