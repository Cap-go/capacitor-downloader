import Foundation

final class DownloadDestinationStore {
    static let shared = DownloadDestinationStore()

    static let userDefaultsKey = "CapacitorDownloaderDestinations"

    private let defaults: UserDefaults
    private let lock = NSLock()
    private let persistenceQueue = DispatchQueue(label: "CapacitorDownloader.DownloadDestinationStore.persistence")
    private var destinations: [String: String]
    private var mutationGeneration: UInt64 = 0
    private var persistedGeneration: UInt64 = 0

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        self.destinations = defaults.dictionary(forKey: Self.userDefaultsKey) as? [String: String] ?? [:]
    }

    func setDestination(_ destination: String, for id: String) {
        lock.lock()
        destinations[id] = destination
        mutationGeneration &+= 1
        lock.unlock()
        schedulePersist()
    }

    func takeDestination(for id: String) -> String? {
        lock.lock()
        guard let destination = destinations.removeValue(forKey: id) else {
            lock.unlock()
            return nil
        }
        mutationGeneration &+= 1
        lock.unlock()
        schedulePersist()
        return destination
    }

    func removeDestination(for id: String) {
        lock.lock()
        guard destinations.removeValue(forKey: id) != nil else {
            lock.unlock()
            return
        }
        mutationGeneration &+= 1
        lock.unlock()
        schedulePersist()
    }

    internal func flushPersistence(_ completion: @escaping () -> Void) {
        persistenceQueue.async {
            DispatchQueue.global(qos: .userInitiated).async(execute: completion)
        }
    }

    internal func testing_holdPersistenceQueue() -> () -> Void {
        let entered = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        let releaseLock = NSLock()
        var released = false
        persistenceQueue.async {
            entered.signal()
            release.wait()
        }
        entered.wait()
        return {
            releaseLock.lock()
            let shouldSignal = !released
            released = true
            releaseLock.unlock()
            if shouldSignal {
                release.signal()
            }
        }
    }

    private func schedulePersist() {
        // Persist latest generation outside `lock` so a synchronous UserDefaults.didChangeNotification
        // observer queued on `.main` cannot deadlock with a main-thread store call, and stale snapshots
        // cannot overwrite newer mutations.
        persistenceQueue.async {
            self.lock.lock()
            if self.persistedGeneration == self.mutationGeneration {
                self.lock.unlock()
                return
            }
            let currentGeneration = self.mutationGeneration
            let snapshot = self.destinations
            self.lock.unlock()

            self.defaults.set(snapshot, forKey: Self.userDefaultsKey)

            self.lock.lock()
            self.persistedGeneration = currentGeneration
            self.lock.unlock()
        }
    }
}
