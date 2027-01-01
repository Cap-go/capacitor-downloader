import Capacitor
import XCTest
@testable import CapacitorDownloaderPlugin

final class DownloadDestinationResolverTests: XCTestCase {
    private let documentsDirectory = URL(fileURLWithPath: "/var/mobile/Documents")

    func testEmptyDestinationFallsBackToDocumentsPlusId() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: nil,
            id: "download-1",
            documentsDirectory: documentsDirectory
        )

        XCTAssertEqual(url, documentsDirectory.appendingPathComponent("download-1"))
    }

    func testBlankDestinationFallsBackToDocumentsPlusId() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "   ",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )

        XCTAssertEqual(url, documentsDirectory.appendingPathComponent("download-1"))
    }

    func testRelativeDestinationUsesDocumentsDirectory() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "downloads/sample.zip",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )

        XCTAssertEqual(url, documentsDirectory.appendingPathComponent("downloads/sample.zip"))
    }

    func testFilesPrefixUsesDocumentsSubfolder() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "files/offline/map.zip",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )
        XCTAssertEqual(url, documentsDirectory.appendingPathComponent("files/offline/map.zip"))
    }

    func testCachePrefixUsesDocumentsCacheSubfolder() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "cache/temp.bin",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )
        XCTAssertEqual(url, documentsDirectory.appendingPathComponent("cache/temp.bin"))
    }

    func testFilesPrefixWithEmptyRelativeReturnsNil() {
        let documents = URL(fileURLWithPath: "/var/mobile/Documents")
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "files/",
            id: "",
            documentsDirectory: documents
        )
        XCTAssertNil(url)
    }

    func testTraversalInFilesPrefixIsRejected() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "files/../secret.txt",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )
        XCTAssertNil(url)
    }

    func testTraversalInCachePrefixIsRejected() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "cache/../../tmp/evil.bin",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )
        XCTAssertNil(url)
    }

    func testTraversalInPrivatePrefixIsRejected() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "private/../../tmp/evil.bin",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )
        XCTAssertNil(url)
    }

    func testPrivatePrefixUsesPluginSupportFolder() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "private/maps/tile.pack",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )
        guard let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else {
            XCTFail("Missing application support directory")
            return
        }
        let expected = support
            .appendingPathComponent("CapacitorDownloader", isDirectory: true)
            .appendingPathComponent("maps/tile.pack")
        XCTAssertEqual(url, expected)
    }

    func testAbsolutePathUsesFileURL() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "/tmp/custom-file.bin",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )

        XCTAssertEqual(url, URL(fileURLWithPath: "/tmp/custom-file.bin"))
    }

    func testFileURLDestinationIsUsedDirectly() {
        let url = DownloadDestinationResolver.resolveDestinationURL(
            destination: "file:///tmp/custom-file.bin",
            id: "download-1",
            documentsDirectory: documentsDirectory
        )

        XCTAssertEqual(url, URL(string: "file:///tmp/custom-file.bin"))
    }
}

final class DownloadDestinationStoreTests: XCTestCase {
    private var defaults: UserDefaults!
    private var store: DownloadDestinationStore!

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "CapacitorDownloaderPluginTests")!
        defaults.removePersistentDomain(forName: "CapacitorDownloaderPluginTests")
        store = DownloadDestinationStore(defaults: defaults)
    }

    override func tearDown() {
        let flushed = expectation(description: "destination store persistence flushed")
        store.flushPersistence {
            flushed.fulfill()
        }
        wait(for: [flushed], timeout: 2.0)
        defaults.removePersistentDomain(forName: "CapacitorDownloaderPluginTests")
        super.tearDown()
    }

    func testRemovalRequiresCurrentDestinationToken() {
        let stale = store.setDestination("old.bin", for: "task")
        let current = store.setDestination("new.bin", for: "task")
        XCTAssertFalse(store.removeDestination(for: "task", matchingToken: stale))
        XCTAssertEqual(store.takeDestination(for: "task"), "new.bin")
        XCTAssertFalse(store.removeDestination(for: "task", matchingToken: current))

        let token = store.setDestination("owned.bin", for: "task")
        XCTAssertTrue(store.removeDestination(for: "task", matchingToken: token))
        XCTAssertNil(store.takeDestination(for: "task"))
        XCTAssertFalse(store.removeDestination(for: "task", matchingToken: token))
    }

    func testRehydratedDestinationsCanBeTakenAndRemovedWithoutTokens() {
        defaults.set(["take": "a.bin", "remove": "b.bin"], forKey: DownloadDestinationStore.userDefaultsKey)
        store = DownloadDestinationStore(defaults: defaults)
        XCTAssertFalse(store.removeDestination(for: "take", matchingToken: UUID()))
        XCTAssertEqual(store.takeDestination(for: "take"), "a.bin")
        store.removeDestination(for: "remove")
        XCTAssertNil(store.takeDestination(for: "remove"))
    }

    func testSetAndTakeDestination() {
        store.setDestination("downloads/file.zip", for: "task-1")

        XCTAssertEqual(store.takeDestination(for: "task-1"), "downloads/file.zip")
        XCTAssertNil(store.takeDestination(for: "task-1"))
    }

    func testRemoveDestination() {
        store.setDestination("downloads/file.zip", for: "task-1")

        store.removeDestination(for: "task-1")

        XCTAssertNil(store.takeDestination(for: "task-1"))
    }

    func testConcurrentSetTakeAndRemoveDoNotLoseDestinations() {
        let count = 60
        for index in 0..<count {
            store.setDestination("files/take-\(index).bin", for: "take-\(index)")
            store.setDestination("files/remove-\(index).bin", for: "remove-\(index)")
        }

        let setQueue = DispatchQueue(label: "DownloadDestinationStoreTests.set", attributes: .concurrent)
        let takeQueue = DispatchQueue(label: "DownloadDestinationStoreTests.take", attributes: .concurrent)
        let removeQueue = DispatchQueue(label: "DownloadDestinationStoreTests.remove", attributes: .concurrent)
        let group = DispatchGroup()
        let resultsLock = NSLock()
        var takenResults: [String: String] = [:]

        for index in 0..<count {
            group.enter()
            setQueue.async {
                self.store.setDestination("files/set-\(index).bin", for: "set-\(index)")
                group.leave()
            }

            group.enter()
            takeQueue.async {
                if let destination = self.store.takeDestination(for: "take-\(index)") {
                    resultsLock.lock()
                    takenResults["take-\(index)"] = destination
                    resultsLock.unlock()
                }
                group.leave()
            }

            group.enter()
            removeQueue.async {
                self.store.removeDestination(for: "remove-\(index)")
                group.leave()
            }
        }

        group.wait()

        for index in 0..<count {
            let takeId = "take-\(index)"
            XCTAssertEqual(takenResults[takeId], "files/take-\(index).bin")
            XCTAssertNil(store.takeDestination(for: takeId))
            XCTAssertNil(store.takeDestination(for: "remove-\(index)"))

            let setId = "set-\(index)"
            XCTAssertEqual(store.takeDestination(for: setId), "files/set-\(index).bin")
            XCTAssertNil(store.takeDestination(for: setId))
        }
    }

    func testConcurrentTakeDestinationReturnsValueExactlyOnce() {
        for index in 0..<25 {
            let id = "race-\(index)"
            let expected = "files/race-\(index).bin"
            store.setDestination(expected, for: id)

            let resultsLock = NSLock()
            var taken: [String] = []
            DispatchQueue.concurrentPerform(iterations: 8) { _ in
                if let destination = store.takeDestination(for: id) {
                    resultsLock.lock()
                    taken.append(destination)
                    resultsLock.unlock()
                }
            }

            XCTAssertEqual(taken, [expected])
            XCTAssertNil(store.takeDestination(for: id))
        }
    }

    func testDidChangeMainQueueObserverDoesNotDeadlockAndPersistsMap() {
        store.setDestination("files/bg.bin", for: "bg-task")
        let initialFlushed = expectation(description: "initial persistence flushed")
        store.flushPersistence {
            initialFlushed.fulfill()
        }
        wait(for: [initialFlushed], timeout: 2.0)

        let observerFired = expectation(description: "UserDefaults didChangeNotification delivered on main queue")
        observerFired.assertForOverFulfill = false
        let observer = NotificationCenter.default.addObserver(
            forName: UserDefaults.didChangeNotification,
            object: defaults,
            queue: .main
        ) { _ in
            observerFired.fulfill()
        }
        defer { NotificationCenter.default.removeObserver(observer) }

        let bgDone = expectation(description: "background take completes")
        DispatchQueue.global(qos: .userInitiated).async {
            XCTAssertEqual(self.store.takeDestination(for: "bg-task"), "files/bg.bin")
            bgDone.fulfill()
        }

        // Calling setDestination on the main thread while the background take posts
        // UserDefaults.didChangeNotification synchronously to `.main` must not deadlock.
        let mainDone = expectation(description: "main set completes")
        DispatchQueue.main.async {
            self.store.setDestination("files/main.bin", for: "main-task")
            mainDone.fulfill()
        }

        wait(for: [bgDone, mainDone, observerFired], timeout: 2.0)
        let flushed = expectation(description: "destination store persistence flushed")
        store.flushPersistence {
            flushed.fulfill()
        }
        wait(for: [flushed], timeout: 2.0)

        let reloaded = DownloadDestinationStore(defaults: defaults)
        XCTAssertNil(reloaded.takeDestination(for: "bg-task"))
        XCTAssertEqual(reloaded.takeDestination(for: "main-task"), "files/main.bin")
        let reloadedFlushed = expectation(description: "reloaded store persistence flushed")
        reloaded.flushPersistence {
            reloadedFlushed.fulfill()
        }
        wait(for: [reloadedFlushed], timeout: 2.0)
    }

    func testFlushPersistenceRunsCompletionOffPersistenceQueue() {
        store.setDestination("files/first.bin", for: "first-task")
        let nestedFlushed = expectation(description: "nested flush completes off persistence queue")

        store.flushPersistence {
            let persistedAfterFirst = self.defaults.dictionary(
                forKey: DownloadDestinationStore.userDefaultsKey
            ) as? [String: String]
            XCTAssertEqual(persistedAfterFirst?["first-task"], "files/first.bin")

            self.store.setDestination("files/second.bin", for: "second-task")
            self.store.flushPersistence {
                let persistedAfterSecond = self.defaults.dictionary(
                    forKey: DownloadDestinationStore.userDefaultsKey
                ) as? [String: String]
                XCTAssertEqual(persistedAfterSecond?["first-task"], "files/first.bin")
                XCTAssertEqual(persistedAfterSecond?["second-task"], "files/second.bin")
                nestedFlushed.fulfill()
            }
        }

        wait(for: [nestedFlushed], timeout: 2.0)
    }
}

final class DownloadSingleStartupTests: XCTestCase {
    override func tearDown() {
        let flushed = expectation(description: "shared destination store flushed")
        DownloadDestinationStore.shared.flushPersistence {
            flushed.fulfill()
        }
        wait(for: [flushed], timeout: 2.0)
        super.tearDown()
    }

    func testSingleDownloadImmediateStopFindsAndCancelsTask() {
        let plugin = CapacitorDownloaderPlugin()
        plugin.load()
        let downloadId = "single-immediate-stop"
        let releasePersistence = DownloadDestinationStore.shared.testing_holdPersistenceQueue()
        defer { releasePersistence() }
        let downloadSettled = expectation(description: "download settled")
        let stopResolved = expectation(description: "stop resolved")

        guard let downloadCall = CAPPluginCall(
            callbackId: "single-stop-download",
            methodName: "download",
            options: [
                "id": downloadId,
                "url": "https://example.invalid/file.bin",
                "destination": "single-immediate-stop.bin"
            ],
            success: { _, _ in XCTFail("download should be cancelled before persistence flush completes") },
            error: { error in
                XCTAssertEqual(error?.message, "Download was cancelled")
                downloadSettled.fulfill()
            }
        ), let stopCall = CAPPluginCall(
            callbackId: "single-stop-call",
            methodName: "stop",
            options: ["id": downloadId],
            success: { _, _ in stopResolved.fulfill() },
            error: { XCTFail("stop should find task immediately: \($0?.message ?? "unknown")") }
        ) else {
            XCTFail("failed to create CAPPluginCall")
            return
        }

        plugin.download(downloadCall)
        plugin.stop(stopCall)
        wait(for: [stopResolved], timeout: 2.0)
        releasePersistence()
        wait(for: [downloadSettled], timeout: 2.0)
        XCTAssertFalse(plugin.hasRegisteredTask(id: downloadId))
    }

    func testSingleDownloadStopInvalidatesIdentityBeforeCancelAndRejectsConcurrentFlush() {
        let plugin = CapacitorDownloaderPlugin()
        plugin.load()
        let downloadId = "single-stop-before-cancel"
        let releasePersistence = DownloadDestinationStore.shared.testing_holdPersistenceQueue()
        defer {
            plugin.testingOnBeforeStopTaskCancel = nil
            releasePersistence()
        }
        let downloadSettled = expectation(description: "download rejected before cancel")
        let stopResolved = expectation(description: "stop resolved")
        let flushRejectedBeforeCancel = DispatchSemaphore(value: 0)
        var identityClearedBeforeCancel = false

        guard let downloadCall = CAPPluginCall(
            callbackId: "single-stop-race-download",
            methodName: "download",
            options: [
                "id": downloadId,
                "url": "https://example.invalid/file.bin",
                "destination": "single-stop-before-cancel.bin"
            ],
            success: { _, _ in
                flushRejectedBeforeCancel.signal()
                XCTFail("download must reject as cancelled when flush runs before task.cancel()")
            },
            error: { error in
                XCTAssertEqual(error?.message, "Download was cancelled")
                flushRejectedBeforeCancel.signal()
                downloadSettled.fulfill()
            }
        ), let stopCall = CAPPluginCall(
            callbackId: "single-stop-race-call",
            methodName: "stop",
            options: ["id": downloadId],
            success: { _, _ in stopResolved.fulfill() },
            error: { XCTFail("stop should succeed: \($0?.message ?? "unknown")") }
        ) else {
            return XCTFail("failed to create CAPPluginCall")
        }

        plugin.testingOnBeforeStopTaskCancel = { cancelledId in
            XCTAssertEqual(cancelledId, downloadId)
            identityClearedBeforeCancel = !plugin.hasRegisteredTask(id: cancelledId)
            releasePersistence()
            XCTAssertEqual(flushRejectedBeforeCancel.wait(timeout: .now() + 2.0), .success)
        }

        plugin.download(downloadCall)
        plugin.stop(stopCall)
        wait(for: [downloadSettled, stopResolved], timeout: 2.0)
        XCTAssertTrue(identityClearedBeforeCancel)
        XCTAssertFalse(plugin.hasRegisteredTask(id: downloadId))
        XCTAssertNil(DownloadDestinationStore.shared.takeDestination(for: downloadId))
    }

    func testSingleDownloadImmediatePauseAndStopFindsTask() {
        let plugin = CapacitorDownloaderPlugin()
        plugin.load()
        let downloadId = "single-immediate-pause"
        let releasePersistence = DownloadDestinationStore.shared.testing_holdPersistenceQueue()
        defer { releasePersistence() }
        let downloadResolved = expectation(description: "download resolved")
        let pauseResolved = expectation(description: "pause resolved")
        let stopResolved = expectation(description: "stop resolved")

        guard let downloadCall = CAPPluginCall(
            callbackId: "single-pause-download",
            methodName: "download",
            options: [
                "id": downloadId,
                "url": "https://example.invalid/file.bin",
                "destination": "single-immediate-pause.bin"
            ],
            success: { result, _ in
                XCTAssertEqual(result?.data?["state"] as? String, "PAUSED")
                downloadResolved.fulfill()
            },
            error: { XCTFail("download should resolve paused: \($0?.message ?? "unknown")") }
        ), let pauseCall = CAPPluginCall(
            callbackId: "single-pause-call",
            methodName: "pause",
            options: ["id": downloadId],
            success: { _, _ in pauseResolved.fulfill() },
            error: { XCTFail("pause should find task immediately: \($0?.message ?? "unknown")") }
        ), let stopCall = CAPPluginCall(
            callbackId: "single-pause-stop-call",
            methodName: "stop",
            options: ["id": downloadId],
            success: { _, _ in stopResolved.fulfill() },
            error: { XCTFail("stop should clean up paused task: \($0?.message ?? "unknown")") }
        ) else {
            XCTFail("failed to create CAPPluginCall")
            return
        }

        plugin.download(downloadCall)
        plugin.pause(pauseCall)
        wait(for: [pauseResolved], timeout: 2.0)
        releasePersistence()
        wait(for: [downloadResolved], timeout: 2.0)
        plugin.stop(stopCall)
        wait(for: [stopResolved], timeout: 2.0)
        XCTAssertFalse(plugin.hasRegisteredTask(id: downloadId))
    }

    func testBatchStartupReservesChildIdDuringPersistenceFlush() {
        let suiteName = "CapacitorDownloaderPluginTests.batchReserve"
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            return XCTFail("failed to create suite defaults")
        }
        defaults.removePersistentDomain(forName: suiteName)
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let plugin = CapacitorDownloaderPlugin(batchStore: DownloadBatchStore(defaults: defaults))
        plugin.load()
        plugin.skipBatchTaskResumeForTests = true
        let releasePersistence = DownloadDestinationStore.shared.testing_holdPersistenceQueue()
        defer { releasePersistence() }
        let batchResolved = expectation(description: "batch resolved")
        let singleRejected = expectation(description: "single rejected")
        let files: JSArray = [["url": "https://example.invalid/a.bin", "destination": "batch-reserve-0.bin"]]
        guard let batchCall = CAPPluginCall(
            callbackId: "batch-reserve-call",
            methodName: "download",
            options: ["id": "batch-reserve", "files": files],
            success: { _, _ in batchResolved.fulfill() },
            error: { XCTFail("batch should resolve: \($0?.message ?? "unknown")") }
        ) else {
            return XCTFail("failed to create batch CAPPluginCall")
        }
        plugin.download(batchCall)
        guard let gen = plugin.batchCoordinatorForTests.generation(for: "batch-reserve") else {
            return XCTFail("expected active batch generation")
        }
        let childId = plugin.batchCoordinatorForTests
            .fileTaskId(batchId: "batch-reserve", generation: gen, fileIndex: 0)
        guard let singleCall = CAPPluginCall(
            callbackId: "batch-reserve-collision",
            methodName: "download",
            options: ["id": childId, "url": "https://example.invalid/b.bin", "destination": "collision.bin"],
            success: { _, _ in XCTFail("single download reusing reserved child id must reject") },
            error: { error in
                XCTAssertEqual(error?.message, "Download already exists")
                singleRejected.fulfill()
            }
        ) else {
            return XCTFail("failed to create single CAPPluginCall")
        }
        plugin.download(singleCall)
        wait(for: [singleRejected], timeout: 2.0)
        releasePersistence()
        wait(for: [batchResolved], timeout: 2.0)
        plugin.tearDownBatchForTests(batchId: "batch-reserve")
    }

}

extension DownloadSingleStartupTests {
    func testDeallocationDuringContinuedProcessingPreservesReplacement() throws {
        try checkDeallocatedStart(continued: true, replace: true)
    }

    func testDeallocationDuringPersistencePreservesReplacement() throws {
        try checkDeallocatedStart(continued: false, replace: true)
    }

    func testDeallocationWithoutReplacementRemovesDestination() throws {
        try checkDeallocatedStart(continued: false, replace: false)
    }

    private func checkDeallocatedStart(continued: Bool, replace: Bool) throws {
        let id = UUID().uuidString
        let release = DownloadDestinationStore.shared.testing_holdPersistenceQueue()
        defer { release() }
        var original: CapacitorDownloaderPlugin? = CapacitorDownloaderPlugin()
        weak var weakOriginal = original
        var fallback: (() -> Void)?
        original?.continuedProcessingForTests.testingSubmitHandler = { _, _, _, _, resume in fallback = resume }
        let rejected = expectation(description: "original rejected")
        original?.download(try XCTUnwrap(CAPPluginCall(
            callbackId: "original", methodName: "download",
            options: [
                "id": id, "url": "https://example.invalid/a", "destination": "old.bin",
                "iosContinuedProcessing": continued, "title": "Original"
            ],
            success: { _, _ in XCTFail("original should reject") },
            error: { error in
                XCTAssertEqual(error?.message, "Download plugin was deallocated before the download could start")
                rejected.fulfill()
            }
        )))
        XCTAssertEqual(original?.hasRegisteredTask(id: id), !continued)
        original = nil
        XCTAssertNil(weakOriginal)

        let replacement = CapacitorDownloaderPlugin()
        replacement.skipSingleTaskResumeForTests = true
        var pending = [rejected]
        if replace {
            let resolved = expectation(description: "replacement resolved")
            pending.append(resolved)
            replacement.download(try XCTUnwrap(CAPPluginCall(
                callbackId: "replacement", methodName: "download",
                options: ["id": id, "url": "https://example.invalid/b", "destination": "new.bin"],
                success: { _, _ in resolved.fulfill() }, error: { XCTFail($0?.message ?? "unexpected rejection") }
            )))
        }
        if continued { try XCTUnwrap(fallback)() }
        release()
        wait(for: pending, timeout: 2)
        XCTAssertEqual(DownloadDestinationStore.shared.takeDestination(for: id), replace ? "new.bin" : nil)
        if replace {
            replacement.stop(try XCTUnwrap(CAPPluginCall(
                callbackId: "stop", methodName: "stop", options: ["id": id],
                success: { _, _ in }, error: { XCTFail($0?.message ?? "stop failed") }
            )))
        }
    }

    func testDeallocatedBatchPreservesReplacementDestinationAndHeader() throws {
        let id = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: id))
        defer { defaults.removePersistentDomain(forName: id) }
        let store = DownloadBatchStore(defaults: defaults)
        let release = DownloadDestinationStore.shared.testing_holdPersistenceQueue()
        defer { release() }
        var original: CapacitorDownloaderPlugin? = CapacitorDownloaderPlugin(batchStore: store)
        weak var weakOriginal = original
        let rejected = expectation(description: "original batch rejected")
        let files: JSArray = [["url": "https://example.invalid/a", "destination": "old.bin"]]
        original?.download(try XCTUnwrap(CAPPluginCall(
            callbackId: "original", methodName: "download", options: ["id": id, "files": files],
            success: { _, _ in XCTFail("original should reject") },
            error: { error in
                XCTAssertEqual(error?.message, "Download plugin was deallocated before the batch could start")
                rejected.fulfill()
            }
        )))
        let generation = try XCTUnwrap(original?.batchCoordinatorForTests.generation(for: id))
        original = nil
        XCTAssertNil(weakOriginal)

        let replacement = CapacitorDownloaderPlugin(batchStore: store)
        replacement.skipBatchTaskResumeForTests = true
        defer { replacement.tearDownBatchForTests(batchId: id) }
        let resolved = expectation(description: "replacement batch resolved")
        let newFiles: JSArray = [["url": "https://example.invalid/b", "destination": "new.bin"]]
        replacement.download(try XCTUnwrap(CAPPluginCall(
            callbackId: "replacement", methodName: "download",
            options: ["id": id, "files": newFiles, "lengthHeader": "X-New-Length"],
            success: { _, _ in resolved.fulfill() }, error: { XCTFail($0?.message ?? "unexpected rejection") }
        )))
        let coordinator = replacement.batchCoordinatorForTests
        XCTAssertEqual(coordinator.generation(for: id), generation)
        let child = coordinator.fileTaskId(batchId: id, generation: generation, fileIndex: 0)
        release()
        wait(for: [rejected, resolved], timeout: 2)
        XCTAssertEqual(DownloadDestinationStore.shared.takeDestination(for: child), "new.bin")
        XCTAssertEqual(DownloadLengthHeaderStore.shared.headerName(for: child), "X-New-Length")
    }
}

private final class RecordedContinuedTask {
    private let lock = NSLock()
    private(set) var completions: [Bool] = []
    private var expirationHandler: (() -> Void)?

    lazy var handle = DownloadContinuedProcessingTaskHandle(
        reportProgress: { _ in },
        complete: { [weak self] success in
            self?.recordCompletion(success)
        },
        setExpirationHandler: { [weak self] handler in
            self?.setExpiration(handler)
        }
    )

    private func recordCompletion(_ success: Bool) {
        lock.lock()
        completions.append(success)
        lock.unlock()
    }

    private func setExpiration(_ handler: @escaping () -> Void) {
        lock.lock()
        expirationHandler = handler
        lock.unlock()
    }

    func triggerExpiration() {
        lock.lock()
        let handler = expirationHandler
        lock.unlock()
        handler?()
    }
}

private struct PendingContinuedSubmission {
    let generation: UInt64?
    let launch: (DownloadContinuedProcessingTaskHandle) -> Void
    let fallback: () -> Void
}

final class DownloadContinuedProcessingTests: XCTestCase {
    private func makePlugin(suiteName: String) -> (CapacitorDownloaderPlugin, UserDefaults)? {
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            XCTFail("defaults failed")
            return nil
        }
        defaults.removePersistentDomain(forName: suiteName)
        let plugin = CapacitorDownloaderPlugin(batchStore: DownloadBatchStore(defaults: defaults))
        plugin.load()
        plugin.skipBatchTaskResumeForTests = true
        return (plugin, defaults)
    }

    private func makeContinuedBatchCall(
        callbackId: String,
        batchId: String,
        destination: String,
        expectCancel: Bool,
        done: XCTestExpectation
    ) -> CAPPluginCall? {
        let files: JSArray = [["url": "https://example.invalid/file.bin", "destination": destination]]
        let options: [String: Any] = [
            "id": batchId, "iosContinuedProcessing": true, "title": callbackId, "files": files
        ]
        return CAPPluginCall(
            callbackId: callbackId,
            methodName: "download",
            options: options,
            success: { _, _ in
                if expectCancel {
                    XCTFail("\(callbackId) must reject")
                } else {
                    done.fulfill()
                }
            },
            error: { error in
                guard expectCancel else { return XCTFail(error?.message ?? "\(callbackId) failed") }
                XCTAssertEqual(error?.message, "Download was cancelled")
                done.fulfill()
            }
        )
    }

    private func makeStopCall(callbackId: String, batchId: String, done: XCTestExpectation) -> CAPPluginCall? {
        CAPPluginCall(
            callbackId: callbackId,
            methodName: "stop",
            options: ["id": batchId],
            success: { _, _ in done.fulfill() },
            error: { XCTFail($0?.message ?? "\(callbackId) failed") }
        )
    }

    func testRestartBeforeFirstLaunchFinishesOldTaskAndPreservesNewBatch() {
        let suiteName = "DownloadContinuedProcessingTests.restart"
        guard let (plugin, defaults) = makePlugin(suiteName: suiteName) else { return }
        defer {
            plugin.continuedProcessingForTests.testingSubmitHandler = nil
            defaults.removePersistentDomain(forName: suiteName)
        }
        var submissions: [PendingContinuedSubmission] = []
        plugin.continuedProcessingForTests.testingSubmitHandler = { _, generation, _, launch, fallback in
            submissions.append(PendingContinuedSubmission(generation: generation, launch: launch, fallback: fallback))
        }
        let batchId = "batch-cp-restart"
        let (batchOneDone, stopOneDone) = (expectation(description: "batchOne"), expectation(description: "stopOne"))
        let (batchTwoDone, stopTwoDone) = (expectation(description: "batchTwo"), expectation(description: "stopTwo"))
        guard
            let batchOne = makeContinuedBatchCall(
                callbackId: "cp-1", batchId: batchId, destination: "cp-r-1.bin",
                expectCancel: true, done: batchOneDone
            ),
            let stopOne = makeStopCall(callbackId: "stop-1", batchId: batchId, done: stopOneDone),
            let batchTwo = makeContinuedBatchCall(
                callbackId: "cp-2", batchId: batchId, destination: "cp-r-2.bin",
                expectCancel: false, done: batchTwoDone
            ),
            let stopTwo = makeStopCall(callbackId: "stop-2", batchId: batchId, done: stopTwoDone)
        else { return XCTFail("call init failed") }

        plugin.download(batchOne)
        plugin.stop(stopOne)
        wait(for: [stopOneDone], timeout: 2.0)
        plugin.download(batchTwo)
        XCTAssertEqual(submissions.count, 2)
        XCTAssertNotEqual(submissions[0].generation, submissions[1].generation)

        let taskOne = RecordedContinuedTask()
        let taskTwo = RecordedContinuedTask()
        submissions[0].launch(taskOne.handle)
        wait(for: [batchOneDone], timeout: 2.0)
        XCTAssertEqual(taskOne.completions, [false])
        XCTAssertTrue(plugin.continuedProcessingForTests.hasActiveSubmissionForTests(
            downloadId: batchId,
            generation: submissions[1].generation
        ))

        submissions[1].launch(taskTwo.handle)
        wait(for: [batchTwoDone], timeout: 2.0)
        XCTAssertEqual(taskTwo.completions, [])
        taskOne.triggerExpiration()
        XCTAssertEqual(plugin.batchCoordinatorForTests.generation(for: batchId), submissions[1].generation)
        XCTAssertEqual(taskTwo.completions, [])

        plugin.stop(stopTwo)
        wait(for: [stopTwoDone], timeout: 2.0)
        XCTAssertEqual(taskTwo.completions, [false])
    }

    func testAbortedLaunchAfterCoordinatorRemovalFinishesOwnTaskWithoutTouchingReplacement() {
        let suiteName = "DownloadContinuedProcessingTests.abortLaunch"
        guard let (plugin, defaults) = makePlugin(suiteName: suiteName) else { return }
        defer {
            plugin.continuedProcessingForTests.testingSubmitHandler = nil
            defaults.removePersistentDomain(forName: suiteName)
        }
        var submissions: [PendingContinuedSubmission] = []
        plugin.continuedProcessingForTests.testingSubmitHandler = { _, generation, _, launch, fallback in
            submissions.append(PendingContinuedSubmission(generation: generation, launch: launch, fallback: fallback))
        }
        let batchId = "batch-cp-abort"
        let (batchOneDone, batchTwoDone) = (expectation(description: "batchOne"), expectation(description: "batchTwo"))
        let stopTwoDone = expectation(description: "stopTwo")
        guard
            let batchOne = makeContinuedBatchCall(
                callbackId: "abort-1", batchId: batchId, destination: "cp-a-1.bin",
                expectCancel: true, done: batchOneDone
            ),
            let batchTwo = makeContinuedBatchCall(
                callbackId: "abort-2", batchId: batchId, destination: "cp-a-2.bin",
                expectCancel: false, done: batchTwoDone
            ),
            let stopTwo = makeStopCall(callbackId: "stop-2", batchId: batchId, done: stopTwoDone)
        else { return XCTFail("call init failed") }

        plugin.download(batchOne)
        guard let genOne = plugin.batchCoordinatorForTests.generation(for: batchId) else {
            return XCTFail("missing genOne")
        }
        _ = plugin.batchCoordinatorForTests.removeBatch(batchId: batchId, generation: genOne, unregisterChildren: true)

        plugin.download(batchTwo)
        let taskTwo = RecordedContinuedTask()
        submissions[1].launch(taskTwo.handle)
        wait(for: [batchTwoDone], timeout: 2.0)

        let taskOne = RecordedContinuedTask()
        submissions[0].launch(taskOne.handle)
        wait(for: [batchOneDone], timeout: 2.0)
        XCTAssertEqual(taskOne.completions, [false])
        XCTAssertFalse(plugin.continuedProcessingForTests.hasActiveSubmissionForTests(
            downloadId: batchId,
            generation: genOne
        ))
        taskOne.triggerExpiration()
        XCTAssertEqual(plugin.batchCoordinatorForTests.generation(for: batchId), submissions[1].generation)
        XCTAssertEqual(taskTwo.completions, [])

        plugin.stop(stopTwo)
        wait(for: [stopTwoDone], timeout: 2.0)
        XCTAssertEqual(taskTwo.completions, [false])
    }

    func testLateLaunchAfterFallbackFinishesOnceOnStopOrImmediateLateArrival() {
        let suiteName = "DownloadContinuedProcessingTests.lateLaunch"
        guard let (plugin, defaults) = makePlugin(suiteName: suiteName) else { return }
        defer {
            plugin.continuedProcessingForTests.testingSubmitHandler = nil
            defaults.removePersistentDomain(forName: suiteName)
        }
        var submissions: [PendingContinuedSubmission] = []
        plugin.continuedProcessingForTests.testingSubmitHandler = { _, generation, _, launch, fallback in
            submissions.append(PendingContinuedSubmission(generation: generation, launch: launch, fallback: fallback))
        }
        let (doneA, stopA) = (expectation(description: "doneA"), expectation(description: "stopA"))
        guard
            let callA = makeContinuedBatchCall(
                callbackId: "late-a", batchId: "batch-late-a", destination: "cp-la.bin",
                expectCancel: false, done: doneA
            ),
            let stopCallA = makeStopCall(callbackId: "stop-a", batchId: "batch-late-a", done: stopA)
        else { return XCTFail("call init failed") }

        plugin.download(callA)
        submissions[0].fallback()
        wait(for: [doneA], timeout: 2.0)
        let taskA = RecordedContinuedTask()
        submissions[0].launch(taskA.handle)
        XCTAssertEqual(taskA.completions, [])
        plugin.stop(stopCallA)
        wait(for: [stopA], timeout: 2.0)
        XCTAssertEqual(taskA.completions, [false])

        let (doneB, stopB) = (expectation(description: "doneB"), expectation(description: "stopB"))
        guard
            let callB = makeContinuedBatchCall(
                callbackId: "late-b", batchId: "batch-late-b", destination: "cp-lb.bin",
                expectCancel: false, done: doneB
            ),
            let stopCallB = makeStopCall(callbackId: "stop-b", batchId: "batch-late-b", done: stopB)
        else { return XCTFail("call init failed") }

        plugin.download(callB)
        submissions[1].fallback()
        wait(for: [doneB], timeout: 2.0)
        plugin.stop(stopCallB)
        wait(for: [stopB], timeout: 2.0)
        let taskB = RecordedContinuedTask()
        submissions[1].launch(taskB.handle)
        XCTAssertEqual(taskB.completions, [false])
    }

    func testExpirationFailsActiveBatchOnceAndIgnoresSupersededGeneration() {
        let suiteName = "DownloadContinuedProcessingTests.expiry"
        guard let (plugin, defaults) = makePlugin(suiteName: suiteName) else { return }
        defer {
            plugin.continuedProcessingForTests.testingSubmitHandler = nil
            defaults.removePersistentDomain(forName: suiteName)
        }
        var submissions: [PendingContinuedSubmission] = []
        plugin.continuedProcessingForTests.testingSubmitHandler = { _, generation, _, launch, fallback in
            submissions.append(PendingContinuedSubmission(generation: generation, launch: launch, fallback: fallback))
        }
        let batchId = "batch-cp-expiry"
        let (doneOne, stopOne) = (expectation(description: "doneOne"), expectation(description: "stopOne"))
        let doneTwo = expectation(description: "doneTwo")
        guard
            let callOne = makeContinuedBatchCall(
                callbackId: "exp-1", batchId: batchId, destination: "cp-e-1.bin",
                expectCancel: false, done: doneOne
            ),
            let stopCallOne = makeStopCall(callbackId: "stop-1", batchId: batchId, done: stopOne),
            let callTwo = makeContinuedBatchCall(
                callbackId: "exp-2", batchId: batchId, destination: "cp-e-2.bin",
                expectCancel: false, done: doneTwo
            )
        else { return XCTFail("call init failed") }

        plugin.download(callOne)
        let taskOne = RecordedContinuedTask()
        submissions[0].launch(taskOne.handle)
        wait(for: [doneOne], timeout: 2.0)
        plugin.stop(stopCallOne)
        wait(for: [stopOne], timeout: 2.0)
        XCTAssertEqual(taskOne.completions, [false])

        plugin.download(callTwo)
        let taskTwo = RecordedContinuedTask()
        submissions[1].launch(taskTwo.handle)
        wait(for: [doneTwo], timeout: 2.0)

        taskOne.triggerExpiration()
        XCTAssertEqual(plugin.batchCoordinatorForTests.generation(for: batchId), submissions[1].generation)
        XCTAssertEqual(taskTwo.completions, [])

        taskTwo.triggerExpiration()
        XCTAssertNil(plugin.batchCoordinatorForTests.generation(for: batchId))
        XCTAssertEqual(taskTwo.completions, [false])
    }
}

final class DownloadSingleContinuedProcessingTests: XCTestCase {
    override func tearDown() {
        let flushed = expectation(description: "shared destination store flushed")
        DownloadDestinationStore.shared.flushPersistence { flushed.fulfill() }
        wait(for: [flushed], timeout: 2.0)
        super.tearDown()
    }

    private func makeContinuedSingleCall(
        callbackId: String,
        downloadId: String,
        destination: String,
        expectCancel: Bool,
        done: XCTestExpectation
    ) -> CAPPluginCall? {
        CAPPluginCall(
            callbackId: callbackId,
            methodName: "download",
            options: [
                "id": downloadId,
                "url": "https://example.invalid/\(destination)",
                "destination": destination,
                "iosContinuedProcessing": true,
                "title": callbackId
            ],
            success: { result, _ in
                if expectCancel {
                    XCTFail("\(callbackId) must reject")
                } else {
                    XCTAssertEqual(result?.data?["state"] as? String, "RUNNING")
                    done.fulfill()
                }
            },
            error: { error in
                guard expectCancel else { return XCTFail(error?.message ?? "\(callbackId) failed") }
                XCTAssertEqual(error?.message, "Download was cancelled")
                done.fulfill()
            }
        )
    }

    private func makeStopCall(callbackId: String, downloadId: String, done: XCTestExpectation) -> CAPPluginCall? {
        CAPPluginCall(
            callbackId: callbackId,
            methodName: "stop",
            options: ["id": downloadId],
            success: { _, _ in done.fulfill() },
            error: { XCTFail($0?.message ?? "\(callbackId) failed") }
        )
    }

    func testSingleDownloadStopDuringContinuedProcessingWaitCancelsAndAllowsIdReuse() {
        let plugin = CapacitorDownloaderPlugin()
        plugin.load()
        plugin.skipSingleTaskResumeForTests = true
        defer { plugin.continuedProcessingForTests.testingSubmitHandler = nil }
        var submissions: [PendingContinuedSubmission] = []
        plugin.continuedProcessingForTests.testingSubmitHandler = { _, generation, _, launch, fallback in
            submissions.append(PendingContinuedSubmission(generation: generation, launch: launch, fallback: fallback))
        }
        let downloadId = "single-cp-stop-reuse"
        let (firstDone, stopOneDone) = (expectation(description: "firstDone"), expectation(description: "stopOneDone"))
        let (secondDone, stopTwoDone) = (expectation(description: "second"), expectation(description: "stopTwo"))
        guard
            let firstCall = makeContinuedSingleCall(
                callbackId: "single-cp-1", downloadId: downloadId, destination: "single-cp-one.bin",
                expectCancel: true, done: firstDone
            ),
            let stopOne = makeStopCall(callbackId: "single-stop-1", downloadId: downloadId, done: stopOneDone),
            let secondCall = makeContinuedSingleCall(
                callbackId: "single-cp-2", downloadId: downloadId, destination: "single-cp-two.bin",
                expectCancel: false, done: secondDone
            ),
            let stopTwo = makeStopCall(callbackId: "single-stop-2", downloadId: downloadId, done: stopTwoDone)
        else { return XCTFail("call init failed") }

        plugin.download(firstCall)
        XCTAssertEqual(submissions.count, 1)
        XCTAssertFalse(plugin.hasRegisteredTask(id: downloadId))
        XCTAssertTrue(plugin.continuedProcessingForTests.hasActiveSubmissionForTests(downloadId: downloadId))

        plugin.stop(stopOne)
        wait(for: [stopOneDone], timeout: 2.0)
        XCTAssertFalse(plugin.hasRegisteredTask(id: downloadId))
        XCTAssertFalse(plugin.continuedProcessingForTests.hasActiveSubmissionForTests(downloadId: downloadId))
        XCTAssertNil(DownloadDestinationStore.shared.takeDestination(for: downloadId))

        plugin.download(secondCall)
        XCTAssertEqual(submissions.count, 2)
        let taskOne = RecordedContinuedTask()
        submissions[0].launch(taskOne.handle)
        wait(for: [firstDone], timeout: 2.0)
        XCTAssertEqual(taskOne.completions, [false])
        XCTAssertFalse(plugin.hasRegisteredTask(id: downloadId))
        XCTAssertTrue(plugin.continuedProcessingForTests.hasActiveSubmissionForTests(downloadId: downloadId))

        let taskTwo = RecordedContinuedTask()
        submissions[1].launch(taskTwo.handle)
        wait(for: [secondDone], timeout: 2.0)
        XCTAssertTrue(plugin.hasRegisteredTask(id: downloadId))
        XCTAssertEqual(taskTwo.completions, [])
        XCTAssertEqual(DownloadDestinationStore.shared.takeDestination(for: downloadId), "single-cp-two.bin")

        plugin.stop(stopTwo)
        wait(for: [stopTwoDone], timeout: 2.0)
        XCTAssertFalse(plugin.hasRegisteredTask(id: downloadId))
        XCTAssertEqual(taskTwo.completions, [false])
    }

    private func makeSemaphoreContinuedCall(
        callbackId: String,
        downloadId: String,
        destination: String,
        expectCancel: Bool,
        done: DispatchSemaphore
    ) -> CAPPluginCall? {
        CAPPluginCall(
            callbackId: callbackId,
            methodName: "download",
            options: [
                "id": downloadId,
                "url": "https://example.invalid/\(destination)",
                "destination": destination,
                "iosContinuedProcessing": true,
                "title": callbackId
            ],
            success: { result, _ in
                if expectCancel {
                    XCTFail("\(callbackId) must reject")
                } else {
                    XCTAssertEqual(result?.data?["state"] as? String, "RUNNING")
                }
                done.signal()
            },
            error: { error in
                if expectCancel {
                    XCTAssertEqual(error?.message, "Download was cancelled")
                } else {
                    XCTFail("\(callbackId) rejected: \(error?.message ?? "unknown")")
                }
                done.signal()
            }
        )
    }

    private func makeSemaphoreStopCall(
        callbackId: String,
        downloadId: String,
        done: DispatchSemaphore
    ) -> CAPPluginCall? {
        CAPPluginCall(
            callbackId: callbackId,
            methodName: "stop",
            options: ["id": downloadId],
            success: { _, _ in done.signal() },
            error: { XCTFail($0?.message ?? "\(callbackId) failed"); done.signal() }
        )
    }

    private func runSingleStopReuseRaceRound(
        plugin: CapacitorDownloaderPlugin,
        downloadId: String,
        round: Int,
        useLaunch: Bool,
        takeNextSubmission: () -> PendingContinuedSubmission?
    ) {
        let (firstDone, stopOneDone) = (DispatchSemaphore(value: 0), DispatchSemaphore(value: 0))
        let (secondDone, stopTwoDone) = (DispatchSemaphore(value: 0), DispatchSemaphore(value: 0))
        let secondSubmitted = DispatchSemaphore(value: 0)
        let expectedDestination = "single-race-two-\(round).bin"
        guard
            let firstCall = makeSemaphoreContinuedCall(
                callbackId: "race-1-\(round)", downloadId: downloadId,
                destination: "single-race-one-\(round).bin", expectCancel: true, done: firstDone
            ),
            let stopOne = makeSemaphoreStopCall(callbackId: "s1-\(round)", downloadId: downloadId, done: stopOneDone),
            let secondCall = makeSemaphoreContinuedCall(
                callbackId: "race-2-\(round)", downloadId: downloadId,
                destination: expectedDestination, expectCancel: false, done: secondDone
            ),
            let stopTwo = makeSemaphoreStopCall(callbackId: "s2-\(round)", downloadId: downloadId, done: stopTwoDone)
        else { return XCTFail("call init failed") }

        plugin.download(firstCall)
        guard let firstSubmission = takeNextSubmission() else { return XCTFail("missing first submission") }
        plugin.stop(stopOne)
        XCTAssertEqual(stopOneDone.wait(timeout: .now() + 2.0), .success)

        let taskOne = RecordedContinuedTask()
        let handleOne = taskOne.handle
        let startGate = DispatchGroup()
        let raceQueue = DispatchQueue.global(qos: .userInitiated)
        startGate.enter()
        raceQueue.async {
            startGate.wait()
            if useLaunch { firstSubmission.launch(handleOne) } else { firstSubmission.fallback() }
        }
        raceQueue.async {
            startGate.wait()
            plugin.download(secondCall)
            secondSubmitted.signal()
        }
        startGate.leave()

        XCTAssertEqual(firstDone.wait(timeout: .now() + 2.0), .success)
        XCTAssertEqual(secondSubmitted.wait(timeout: .now() + 2.0), .success)
        guard let secondSubmission = takeNextSubmission() else { return XCTFail("missing second submission") }
        let taskTwo = RecordedContinuedTask()
        secondSubmission.launch(taskTwo.handle)
        XCTAssertEqual(secondDone.wait(timeout: .now() + 2.0), .success)
        if useLaunch { XCTAssertEqual(taskOne.completions, [false]) }
        XCTAssertEqual(taskTwo.completions, [])
        XCTAssertEqual(DownloadDestinationStore.shared.takeDestination(for: downloadId), expectedDestination)

        plugin.stop(stopTwo)
        XCTAssertEqual(stopTwoDone.wait(timeout: .now() + 2.0), .success)
        XCTAssertEqual(taskTwo.completions, [false])
    }

    func testSingleDownloadStopImmediateReuseRacesAgainstLateLaunchAndFallback() {
        let plugin = CapacitorDownloaderPlugin()
        plugin.load()
        plugin.skipSingleTaskResumeForTests = true
        let submissionLock = NSLock()
        var pendingSubmissions: [PendingContinuedSubmission] = []
        defer { plugin.continuedProcessingForTests.testingSubmitHandler = nil }
        plugin.continuedProcessingForTests.testingSubmitHandler = { _, generation, _, launch, fallback in
            submissionLock.lock()
            pendingSubmissions.append(
                PendingContinuedSubmission(generation: generation, launch: launch, fallback: fallback)
            )
            submissionLock.unlock()
        }
        let takeNextSubmission: () -> PendingContinuedSubmission? = {
            submissionLock.lock()
            defer { submissionLock.unlock() }
            return pendingSubmissions.isEmpty ? nil : pendingSubmissions.removeFirst()
        }
        for round in 0..<150 {
            runSingleStopReuseRaceRound(
                plugin: plugin,
                downloadId: "single-cp-race-reuse",
                round: round,
                useLaunch: round.isMultiple(of: 2),
                takeNextSubmission: takeNextSubmission
            )
        }
    }
}

final class DownloadSingleSessionStopTests: XCTestCase {
    override func tearDown() {
        let flushed = expectation(description: "shared destination store flushed")
        DownloadDestinationStore.shared.flushPersistence { flushed.fulfill() }
        wait(for: [flushed], timeout: 2.0)
        super.tearDown()
    }

    private func makeSingleCall(
        callbackId: String,
        downloadId: String,
        network: String?,
        done: XCTestExpectation
    ) -> CAPPluginCall? {
        var options: [String: Any] = [
            "id": downloadId,
            "url": "https://example.invalid/\(downloadId).bin",
            "destination": "\(downloadId).bin"
        ]
        if let network { options["network"] = network }
        return CAPPluginCall(
            callbackId: callbackId,
            methodName: "download",
            options: options,
            success: { _, _ in done.fulfill() },
            error: { XCTFail($0?.message ?? "\(callbackId) failed") }
        )
    }

    private func makeStopCall(callbackId: String, downloadId: String, done: XCTestExpectation) -> CAPPluginCall? {
        CAPPluginCall(
            callbackId: callbackId,
            methodName: "stop",
            options: ["id": downloadId],
            success: { _, _ in done.fulfill() },
            error: { XCTFail($0?.message ?? "\(callbackId) failed") }
        )
    }

    private func cleanPersistedGenerations(taskId: Int) {
        DownloadTaskGenerationStore.shared.removeGeneration(
            forSessionIdentifier: DownloadSessionIdentifiers.main,
            taskIdentifier: taskId
        )
        DownloadTaskGenerationStore.shared.removeGeneration(
            forSessionIdentifier: DownloadSessionIdentifiers.wifiOnly,
            taskIdentifier: taskId
        )
    }

    func testStopWifiOnlyDownloadClearsOwnGenerationAndPreservesMainSessionTaskWithSameId() {
        let plugin = CapacitorDownloaderPlugin()
        plugin.load()
        plugin.skipSingleTaskResumeForTests = true
        let wifiId = "wifi-same-task-id-\(UUID().uuidString)"
        let wifiPrefix = "\(DownloadSessionIdentifiers.wifiOnly)\(DownloadTaskGenerationKey.separator)"
        let existingWifiKeys = plugin.registeredTaskGenerationKeysForTests().filter { $0.hasPrefix(wifiPrefix) }

        let (wifiUp, wifiStopped) = (expectation(description: "wifi"), expectation(description: "stopWifi"))
        guard
            let wifiCall = makeSingleCall(callbackId: "w-dl", downloadId: wifiId, network: "wifi-only", done: wifiUp),
            let stopWifi = makeStopCall(callbackId: "w-stop", downloadId: wifiId, done: wifiStopped)
        else { return XCTFail("failed to create CAPPluginCall") }

        plugin.download(wifiCall)
        wait(for: [wifiUp], timeout: 2.0)

        let newWifiKeys = plugin.registeredTaskGenerationKeysForTests()
            .filter { $0.hasPrefix(wifiPrefix) }
            .subtracting(existingWifiKeys)
        guard
            let wifiKey = newWifiKeys.first,
            let taskId = Int(wifiKey.dropFirst(wifiPrefix.count))
        else { return XCTFail("missing wifi-only task generation key") }

        let mainKey = DownloadTaskGenerationKey.storageKey(
            sessionIdentifier: DownloadSessionIdentifiers.main, taskIdentifier: taskId
        )
        defer { cleanPersistedGenerations(taskId: taskId) }

        plugin.testing_setTaskGeneration(
            42, sessionIdentifier: DownloadSessionIdentifiers.main, taskIdentifier: taskId
        )
        XCTAssertNotNil(DownloadTaskGenerationStore.shared.allGenerations()[wifiKey])
        XCTAssertEqual(DownloadTaskGenerationStore.shared.allGenerations()[mainKey], 42)
        XCTAssertTrue(plugin.registeredTaskGenerationKeysForTests().contains(mainKey))

        plugin.stop(stopWifi)
        wait(for: [wifiStopped], timeout: 2.0)
        XCTAssertFalse(plugin.registeredTaskGenerationKeysForTests().contains(wifiKey))
        XCTAssertNil(DownloadTaskGenerationStore.shared.allGenerations()[wifiKey])
        XCTAssertTrue(plugin.registeredTaskGenerationKeysForTests().contains(mainKey))
        XCTAssertEqual(DownloadTaskGenerationStore.shared.allGenerations()[mainKey], 42)
    }
}

final class DownloadBatchProgressTests: XCTestCase {
    private var batchDefaults: UserDefaults!

    override func setUp() {
        batchDefaults = UserDefaults(suiteName: "CapacitorDownloaderPluginTests.batch")!
        batchDefaults.removePersistentDomain(forName: "CapacitorDownloaderPluginTests.batch")
    }

    override func tearDown() {
        batchDefaults.removePersistentDomain(forName: "CapacitorDownloaderPluginTests.batch")
    }

    func testOverallProgressAveragesFiles() {
        let overall = DownloadBatchProgress.overallProgress(fileProgress: [1, 0.5, 0], fileCount: 3)
        XCTAssertEqual(overall, 0.5, accuracy: 0.0001)
    }

    func testBatchCancellationNeedsResolvedPathNotWhitespaceDestination() {
        let documents = URL(fileURLWithPath: "/var/mobile/Documents")
        let childId = "bundle#0"
        let whitespace = "   "
        guard let resolved = DownloadDestinationResolver.resolveDestinationURL(
            destination: whitespace,
            id: childId,
            documentsDirectory: documents
        ) else {
            XCTFail("expected resolved destination")
            return
        }
        let resolvedPath = resolved.path

        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }

        coordinator.recordMovedDestination(batchId: "bundle", generation: generation, fileIndex: 0, destination: resolvedPath)
        XCTAssertEqual(coordinator.destinationsForCancellation(batchId: "bundle"), [resolvedPath])

        let mistakenCleanupTarget = DownloadDestinationResolver.resolveDestinationURL(
            destination: whitespace,
            id: "cleanup",
            documentsDirectory: documents
        )?.path
        XCTAssertNotEqual(mistakenCleanupTarget, resolvedPath)

        coordinator.removeBatch(batchId: "bundle")
        store.clear()
    }

    func testLoadRestoresGenerationsBeforeRegisteringDelegate() {
        DownloadIdGenerationStore.shared.setGeneration(11, forDownloadId: "episode")
        let plugin = CapacitorDownloaderPlugin()
        plugin.load()
        XCTAssertTrue(plugin.didRestoreGenerationsBeforeDelegateRegistration)
    }

    func testLoadRestoresBackgroundTasksForMainAndWifiOnlySessions() {
        let plugin = CapacitorDownloaderPlugin()
        XCTAssertFalse(plugin.hasRegisteredTask(id: "restored-single"))

        plugin.load()
        XCTAssertTrue(plugin.restoredBackgroundSessionIdentifiers.contains(DownloadSessionIdentifiers.main))
        XCTAssertTrue(plugin.restoredBackgroundSessionIdentifiers.contains(DownloadSessionIdentifiers.wifiOnly))

        // Simulators cannot create background URLSession download tasks reliably; exercise rehydration directly.
        let session = DownloadBackgroundSessionManager.shared.session(
            allowsCellularAccess: true,
            preferForegroundCapable: true
        )
        let downloadTask = session.downloadTask(with: URL(string: "https://example.com/file.bin")!)
        downloadTask.taskDescription = "restored-single"
        plugin.rehydrateBackgroundDownloadTasks([downloadTask])
        XCTAssertTrue(plugin.hasRegisteredTask(id: "restored-single"))
    }

    func testStaleChildGenerationDoesNotFailActiveBatch() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let firstGeneration = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected first batch")
            return
        }
        let staleTaskId = coordinator.fileTaskId(batchId: "bundle", generation: firstGeneration, fileIndex: 0)
        coordinator.registerChildTask(batchId: "bundle", taskId: staleTaskId, fileIndex: 0)
        coordinator.removeBatch(batchId: "bundle", unregisterChildren: false)

        guard let secondGeneration = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected second batch")
            return
        }
        XCTAssertNotEqual(firstGeneration, secondGeneration)
        XCTAssertNil(coordinator.activeChildParts(for: staleTaskId))
        XCTAssertNil(coordinator.beginFailure(batchId: "bundle", generation: firstGeneration))
        XCTAssertNotNil(coordinator.beginFailure(batchId: "bundle", generation: secondGeneration))
        coordinator.removeBatch(batchId: "bundle")
        store.clear()
    }

    func testBatchCoordinatorParsesRegisteredTaskId() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 3, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        let taskId = coordinator.fileTaskId(batchId: "bundle", generation: generation, fileIndex: 2)
        coordinator.registerChildTask(batchId: "bundle", taskId: taskId, fileIndex: 2)
        let parts = coordinator.childParts(for: taskId)
        XCTAssertEqual(parts?.batchId, "bundle")
        XCTAssertEqual(parts?.generation, generation)
        XCTAssertEqual(parts?.fileIndex, 2)
        XCTAssertNil(coordinator.childParts(for: "report#1:0"))
        coordinator.removeBatch(batchId: "bundle")
        store.clear()
    }

    func testChildFileStatusSurvivesBatchTeardownAfterSuccess() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "maestro-ios-batch", fileCount: 2, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        let child0 = coordinator.fileTaskId(batchId: "maestro-ios-batch", generation: generation, fileIndex: 0)
        let child1 = coordinator.fileTaskId(batchId: "maestro-ios-batch", generation: generation, fileIndex: 1)
        coordinator.registerChildTask(batchId: "maestro-ios-batch", taskId: child0, fileIndex: 0)
        coordinator.registerChildTask(batchId: "maestro-ios-batch", taskId: child1, fileIndex: 1)

        XCTAssertEqual(
            coordinator.markFileCompleted(
                batchId: "maestro-ios-batch",
                generation: generation,
                fileIndex: 0,
                movedDestination: "/tmp/maestro-ios-a.bin"
            ),
            .inProgress(overall: 0.5)
        )
        let firstStatus = coordinator.childFileStatus(taskId: child0)
        XCTAssertEqual(firstStatus?.state, "DONE")
        XCTAssertEqual(firstStatus?.path, "/tmp/maestro-ios-a.bin")

        XCTAssertEqual(
            coordinator.markFileCompleted(
                batchId: "maestro-ios-batch",
                generation: generation,
                fileIndex: 1,
                movedDestination: "/tmp/maestro-ios-b.bin"
            ),
            .allSucceeded(batchId: "maestro-ios-batch", generation: generation)
        )
        XCTAssertFalse(coordinator.isBatch(batchId: "maestro-ios-batch"))

        let doneAfterTeardown = coordinator.childFileStatus(taskId: child0)
        XCTAssertEqual(doneAfterTeardown?.state, "DONE")
        XCTAssertEqual(doneAfterTeardown?.path, "/tmp/maestro-ios-a.bin")
        let secondAfterTeardown = coordinator.childFileStatus(taskId: child1)
        XCTAssertEqual(secondAfterTeardown?.state, "DONE")
        XCTAssertEqual(secondAfterTeardown?.path, "/tmp/maestro-ios-b.bin")
        store.clear()
    }

    func testBatchCoordinatorAcceptsLargeFileCount() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "big", fileCount: 40, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        XCTAssertGreaterThan(generation, 0)
        coordinator.removeBatch(batchId: "big")
        store.clear()
    }

    func testBatchProgressPersistenceDebouncesRapidCompletions() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "debounce", fileCount: 50, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }

        for fileIndex in 0..<40 {
            coordinator.recordMovedDestination(
                batchId: "debounce",
                generation: generation,
                fileIndex: fileIndex,
                destination: "/tmp/debounce-\(fileIndex).bin"
            )
        }

        XCTAssertLessThan(
            store.saveInvocationCountForTests,
            5,
            "rapid destination updates should debounce UserDefaults writes"
        )

        coordinator.flushPersistenceForTests()

        let stored = store.load()["debounce"]
        XCTAssertEqual(stored?.savedDestinations.count, 40)
        XCTAssertGreaterThanOrEqual(store.saveInvocationCountForTests, 1)

        coordinator.removeBatch(batchId: "debounce")
        store.clear()
    }

    func testDownloadBatchEnqueuesFortyFilesThroughPlugin() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let plugin = CapacitorDownloaderPlugin(batchStore: store)
        plugin.load()
        let files: JSArray = (0..<40).map { index in
            [
                "url": "https://example.com/\(index).bin",
                "destination": "batch-entry-\(index).bin",
            ] as JSObject
        }
        plugin.skipBatchTaskResumeForTests = true
        let expectation = expectation(description: "batch enqueue")
        let options: [AnyHashable: Any] = [
            "id": "forty-batch",
            "files": files,
        ]
        guard let call = CAPPluginCall(
            callbackId: "batch-entry",
            methodName: "download",
            options: options,
            success: { result, _ in
                XCTAssertEqual(result?.data?["id"] as? String, "forty-batch")
                expectation.fulfill()
            },
            error: { error in
                XCTFail("batch download should resolve: \(error?.message ?? "unknown")")
            }
        ) else {
            XCTFail("failed to create CAPPluginCall")
            return
        }
        plugin.download(call)
        wait(for: [expectation], timeout: 5)
        let childIds = plugin.batchCoordinatorForTests.childTaskIds(batchId: "forty-batch")
        XCTAssertEqual(childIds.count, 40)
        XCTAssertEqual(plugin.batchCoordinatorForTests.fileCount(batchId: "forty-batch"), 40)
        if let generation = plugin.batchCoordinatorForTests.generation(for: "forty-batch") {
            let lastTaskId = plugin.batchCoordinatorForTests.fileTaskId(batchId: "forty-batch", generation: generation, fileIndex: 39)
            XCTAssertTrue(childIds.contains(lastTaskId))
        }
        plugin.tearDownBatchForTests(batchId: "forty-batch")
    }

    func testCancelFilesReportsUnimplementedOnIOS() {
        let plugin = CapacitorDownloaderPlugin()
        XCTAssertTrue(plugin.pluginMethods.contains { $0.name == "cancelFiles" })

        let expectation = expectation(description: "cancelFiles unimplemented")
        guard let call = CAPPluginCall(
            callbackId: "cancel-files-ios",
            methodName: "cancelFiles",
            options: ["id": "batch", "fileIndexes": [0], "onlyWaiting": true],
            success: { _, _ in
                XCTFail("cancelFiles should be unimplemented on iOS")
            },
            error: { error in
                XCTAssertEqual(error?.code, "UNIMPLEMENTED")
                expectation.fulfill()
            }
        ) else {
            XCTFail("failed to create CAPPluginCall")
            return
        }
        plugin.cancelFiles(call)
        wait(for: [expectation], timeout: 5)
    }

    func testBatchStartupSnapshotHonoursPausedAndCancelled() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 2, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        coordinator.setPaused(batchId: "bundle", paused: true)
        var snapshot = coordinator.batchStartupSnapshot(batchId: "bundle", generation: generation)
        XCTAssertTrue(snapshot.allowed)
        XCTAssertTrue(snapshot.paused)

        let childA = coordinator.fileTaskId(batchId: "bundle", generation: generation, fileIndex: 0)
        let childB = coordinator.fileTaskId(batchId: "bundle", generation: generation, fileIndex: 1)
        snapshot = coordinator.registerStartupChildren(
            batchId: "bundle",
            generation: generation,
            children: [(childA, 0), (childB, 1)]
        )
        XCTAssertTrue(snapshot.allowed)
        XCTAssertTrue(snapshot.paused)
        XCTAssertEqual(Set(coordinator.childTaskIds(batchId: "bundle")), Set([childA, childB]))

        coordinator.markCancelled(batchId: "bundle")
        XCTAssertFalse(coordinator.batchStartupSnapshot(batchId: "bundle", generation: generation).allowed)
        XCTAssertFalse(
            coordinator.registerStartupChildren(batchId: "bundle", generation: generation, children: [(childA, 0)]).allowed
        )

        coordinator.removeBatch(batchId: "bundle")
        store.clear()
    }

    func testRecordMovedDestinationReturnsFalseWhenBatchCancelled() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        coordinator.markCancelled(batchId: "bundle")
        XCTAssertFalse(
            coordinator.recordMovedDestination(
                batchId: "bundle",
                generation: generation,
                fileIndex: 0,
                destination: "/tmp/file.bin"
            )
        )
        coordinator.removeBatch(batchId: "bundle")
        store.clear()
    }

    func testPrepareDestinationReplacementRejectsUnregisteredCancelledBatchChild() throws {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        let childId = coordinator.fileTaskId(batchId: "bundle", generation: generation, fileIndex: 0)
        coordinator.registerChildTask(batchId: "bundle", taskId: childId, fileIndex: 0)
        coordinator.markCancelled(batchId: "bundle")
        coordinator.unregisterChildTask(childId)
        XCTAssertTrue(coordinator.isBatchFormattedTaskId(childId))

        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let destination = directory.appendingPathComponent("file.bin")
        try Data("keep".utf8).write(to: destination)
        defer { try? FileManager.default.removeItem(at: directory) }

        XCTAssertFalse(try coordinator.prepareDestinationReplacement(taskId: childId, destinationURL: destination))
        XCTAssertTrue(FileManager.default.fileExists(atPath: destination.path))
        coordinator.removeBatch(batchId: "bundle")
        store.clear()
    }

    func testActiveChildPartsIgnoresUnregisteredBatchShapedSingleDownloadId() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "report", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        XCTAssertNotNil(coordinator.generation(for: "report"))
        XCTAssertNil(coordinator.activeChildParts(for: "report#\(generation):99"))
        coordinator.removeBatch(batchId: "report")
        store.clear()
    }

    func testPrepareDestinationReplacementAllowsBatchShapedSingleDownloadId() throws {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        let taskId = "report#1:0"
        XCTAssertFalse(coordinator.isOwnedBatchChild(taskId: taskId))

        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let destination = directory.appendingPathComponent("file.bin")
        try Data("keep".utf8).write(to: destination)
        defer { try? FileManager.default.removeItem(at: directory) }

        XCTAssertTrue(try coordinator.prepareDestinationReplacement(taskId: taskId, destinationURL: destination))
        XCTAssertFalse(FileManager.default.fileExists(atPath: destination.path))
        store.clear()
    }

    func testPrepareDestinationReplacementRejectsCancelledBatchChild() throws {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        let childId = coordinator.fileTaskId(batchId: "bundle", generation: generation, fileIndex: 0)
        coordinator.registerChildTask(batchId: "bundle", taskId: childId, fileIndex: 0)

        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let destination = directory.appendingPathComponent("file.bin")
        try Data("keep".utf8).write(to: destination)
        defer { try? FileManager.default.removeItem(at: directory) }

        coordinator.markCancelled(batchId: "bundle")
        XCTAssertFalse(try coordinator.prepareDestinationReplacement(taskId: childId, destinationURL: destination))
        XCTAssertTrue(FileManager.default.fileExists(atPath: destination.path))

        coordinator.removeBatch(batchId: "bundle")
        store.clear()
    }

    func testStartBatchClearsOnlySameBatchIdFinishedChildren() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let archiveGeneration = coordinator.startBatch(batchId: "media#archive", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected archive batch")
            return
        }
        let archiveChild = coordinator.fileTaskId(batchId: "media#archive", generation: archiveGeneration, fileIndex: 0)
        _ = coordinator.registerStartupChildren(
            batchId: "media#archive",
            generation: archiveGeneration,
            children: [(archiveChild, 0)]
        )
        _ = coordinator.markFileCompleted(batchId: "media#archive", generation: archiveGeneration, fileIndex: 0)
        XCTAssertEqual(coordinator.childFileStatus(taskId: archiveChild)?.0, "DONE")

        guard coordinator.startBatch(batchId: "media", fileCount: 1, singleDownloadIds: []) != nil else {
            XCTFail("expected media batch")
            return
        }
        XCTAssertEqual(coordinator.childFileStatus(taskId: archiveChild)?.0, "DONE")

        coordinator.removeBatch(batchId: "media")
        store.clear()
    }

    func testBatchStartupResumeOutcomeTreatsFastCompletionAsProceed() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        _ = coordinator.registerStartupChildren(
            batchId: "bundle",
            generation: generation,
            children: [(coordinator.fileTaskId(batchId: "bundle", generation: generation, fileIndex: 0), 0)]
        )
        _ = coordinator.markFileCompleted(batchId: "bundle", generation: generation, fileIndex: 0)
        XCTAssertFalse(coordinator.isBatch(batchId: "bundle"))
        switch coordinator.batchStartupResumeOutcome(batchId: "bundle", generation: generation) {
        case .proceed(let paused):
            XCTAssertFalse(paused)
        case .abort:
            XCTFail("expected fast completion to allow resolve")
        }
        store.clear()
    }

    func testTakeBatchForStopRemovesBatchAndReturnsChildren() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        let childId = coordinator.fileTaskId(batchId: "bundle", generation: generation, fileIndex: 0)
        let startup = coordinator.registerStartupChildren(
            batchId: "bundle",
            generation: generation,
            children: [(childId, 0)]
        )
        XCTAssertTrue(startup.allowed)

        let stopSnapshot = coordinator.takeBatchForStop(batchId: "bundle")
        XCTAssertNotNil(stopSnapshot)
        XCTAssertEqual(stopSnapshot?.childTaskIds, [childId])
        XCTAssertFalse(coordinator.isBatch(batchId: "bundle"))
        XCTAssertFalse(coordinator.batchStartupSnapshot(batchId: "bundle", generation: generation).allowed)
        store.clear()
    }

    func testStopBeforeStartupRegistrationRejectsChildren() {
        let store = DownloadBatchStore(defaults: batchDefaults)
        let coordinator = DownloadBatchCoordinator(store: store)
        guard let generation = coordinator.startBatch(batchId: "bundle", fileCount: 1, singleDownloadIds: []) else {
            XCTFail("expected batch to start")
            return
        }
        let childId = coordinator.fileTaskId(batchId: "bundle", generation: generation, fileIndex: 0)
        _ = coordinator.takeBatchForStop(batchId: "bundle")
        let startup = coordinator.registerStartupChildren(
            batchId: "bundle",
            generation: generation,
            children: [(childId, 0)]
        )
        XCTAssertFalse(startup.allowed)
        XCTAssertFalse(coordinator.isOwnedBatchChild(taskId: childId))
        store.clear()
    }
}

final class DownloadCompletedNotificationTextTests: XCTestCase {
    func testNormalizeRejectsBlank() {
        XCTAssertNil(DownloadCompletedNotificationText.normalize(nil))
        XCTAssertNil(DownloadCompletedNotificationText.normalize(""))
        XCTAssertNil(DownloadCompletedNotificationText.normalize("  "))
    }

    func testNormalizeTrims() {
        XCTAssertEqual(DownloadCompletedNotificationText.normalize("  Ready  "), "Ready")
    }
}

final class DownloadFailedNotificationStoreTests: XCTestCase {
    private var defaults: UserDefaults!
    private var store: DownloadFailedNotificationStore!

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "CapacitorDownloaderFailedNotificationTests")!
        defaults.removePersistentDomain(forName: "CapacitorDownloaderFailedNotificationTests")
        store = DownloadFailedNotificationStore(defaults: defaults)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: "CapacitorDownloaderFailedNotificationTests")
        super.tearDown()
    }

    func testSetAndTakeText() {
        store.setText("  Tap to retry  ", for: "task-1", generation: 1)

        XCTAssertEqual(store.takeText(for: "task-1", generation: 1), "Tap to retry")
        XCTAssertNil(store.takeText(for: "task-1", generation: 1))
    }

    func testRemoveText() {
        store.setText("Try again", for: "task-1", generation: 1)
        store.removeText(for: "task-1", generation: 1)
        XCTAssertNil(store.takeText(for: "task-1", generation: 1))
    }
}

final class DownloadCompletedNotificationStoreTests: XCTestCase {
    private var defaults: UserDefaults!
    private var store: DownloadCompletedNotificationStore!

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "CapacitorDownloaderNotificationTests")!
        defaults.removePersistentDomain(forName: "CapacitorDownloaderNotificationTests")
        store = DownloadCompletedNotificationStore(defaults: defaults)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: "CapacitorDownloaderNotificationTests")
        super.tearDown()
    }

    func testSetAndTakeText() {
        store.setText("  Finished  ", for: "task-1", generation: 1)

        XCTAssertEqual(store.takeText(for: "task-1", generation: 1), "Finished")
        XCTAssertNil(store.takeText(for: "task-1", generation: 1))
    }

    func testRemoveText() {
        store.setText("Done", for: "task-1", generation: 1)
        store.removeText(for: "task-1", generation: 1)
        XCTAssertNil(store.takeText(for: "task-1", generation: 1))
    }

    func testGenerationMismatchLeavesStoredText() {
        store.setText("New", for: "task-1", generation: 2)
        store.removeText(for: "task-1", generation: 1)
        XCTAssertEqual(store.takeText(for: "task-1", generation: 2), "New")
    }

    func testTakeTextWithoutTaskGenerationUsesStoredEntry() {
        store.setText("Ready", for: "task-1", generation: 3)
        XCTAssertEqual(store.takeText(for: "task-1", generation: nil), "Ready")
    }

    func testConcurrentUpdatesDoNotDropEntries() {
        let ids = (0..<50).map { "task-\($0)" }
        DispatchQueue.concurrentPerform(iterations: ids.count) { index in
            store.setText("Body \(index)", for: ids[index], generation: 1)
        }

        for (index, id) in ids.enumerated() {
            XCTAssertEqual(store.takeText(for: id, generation: 1), "Body \(index)")
        }
    }
}

final class DownloadIdGenerationStoreTests: XCTestCase {
    private var defaults: UserDefaults!
    private var store: DownloadIdGenerationStore!

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "CapacitorDownloaderIdGenerationTests")!
        defaults.removePersistentDomain(forName: "CapacitorDownloaderIdGenerationTests")
        store = DownloadIdGenerationStore(defaults: defaults)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: "CapacitorDownloaderIdGenerationTests")
        super.tearDown()
    }

    func testPersistedGenerationSurvivesRelaunch() {
        store.setGeneration(3, forDownloadId: "episode-12")
        let restored = DownloadIdGenerationStore(defaults: defaults)
        XCTAssertEqual(restored.allGenerations()["episode-12"], 3)
        let next = (restored.allGenerations()["episode-12"] ?? 0) &+ 1
        XCTAssertEqual(next, 4)
    }

    func testNextGenerationAfterRelaunchDoesNotReuseStoredValue() {
        store.setGeneration(1, forDownloadId: "shared-id")
        let relaunched = DownloadIdGenerationStore(defaults: defaults)
        let generations = relaunched.allGenerations()
        let next = (generations["shared-id"] ?? 0) &+ 1
        XCTAssertEqual(next, 2)
    }
}

final class DownloadTaskGenerationStoreTests: XCTestCase {
    private var defaults: UserDefaults!
    private var store: DownloadTaskGenerationStore!

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "CapacitorDownloaderTaskGenerationTests")!
        defaults.removePersistentDomain(forName: "CapacitorDownloaderTaskGenerationTests")
        store = DownloadTaskGenerationStore(defaults: defaults)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: "CapacitorDownloaderTaskGenerationTests")
        super.tearDown()
    }

    func testPersistAndRestoreGeneration() {
        store.setGeneration(7, forSessionIdentifier: DownloadSessionIdentifiers.main, taskIdentifier: 42)
        let key = DownloadTaskGenerationKey.storageKey(sessionIdentifier: DownloadSessionIdentifiers.main, taskIdentifier: 42)
        XCTAssertEqual(store.allGenerations()[key], 7)
        store.removeGeneration(forSessionIdentifier: DownloadSessionIdentifiers.main, taskIdentifier: 42)
        XCTAssertNil(store.allGenerations()[key])
    }

    func testSameTaskIdentifierAcrossSessionsDoesNotCollide() {
        store.setGeneration(1, forSessionIdentifier: DownloadSessionIdentifiers.main, taskIdentifier: 9)
        store.setGeneration(2, forSessionIdentifier: DownloadSessionIdentifiers.wifiOnly, taskIdentifier: 9)
        store.setGeneration(3, forSessionIdentifier: DownloadSessionIdentifiers.foregroundCapable, taskIdentifier: 9)
        let all = store.allGenerations()
        XCTAssertEqual(
            all[DownloadTaskGenerationKey.storageKey(sessionIdentifier: DownloadSessionIdentifiers.main, taskIdentifier: 9)],
            1
        )
        XCTAssertEqual(
            all[DownloadTaskGenerationKey.storageKey(sessionIdentifier: DownloadSessionIdentifiers.wifiOnly, taskIdentifier: 9)],
            2
        )
        XCTAssertEqual(
            all[DownloadTaskGenerationKey.storageKey(sessionIdentifier: DownloadSessionIdentifiers.foregroundCapable, taskIdentifier: 9)],
            3
        )
    }

    func testLegacyBareTaskIdentifierMapsToMainSession() {
        defaults.set(["55": NSNumber(value: 4)], forKey: DownloadTaskGenerationStore.userDefaultsKey)
        let key = DownloadTaskGenerationKey.storageKey(sessionIdentifier: DownloadSessionIdentifiers.main, taskIdentifier: 55)
        XCTAssertEqual(store.allGenerations()[key], 4)
    }
}

final class DownloadSessionIdentifiersTests: XCTestCase {
    func testRecognizesPluginSessionIdentifiers() {
        XCTAssertTrue(DownloadSessionIdentifiers.isPluginSession(DownloadSessionIdentifiers.main))
        XCTAssertTrue(DownloadSessionIdentifiers.isPluginSession(DownloadSessionIdentifiers.wifiOnly))
        XCTAssertFalse(DownloadSessionIdentifiers.isPluginSession("com.example.other"))
    }

    func testContinuedProcessingIdentifiersUseBundlePrefix() {
        let bundleId = Bundle.main.bundleIdentifier ?? "CapacitorDownloader"
        let taskId = DownloadSessionIdentifiers.continuedProcessingTaskIdentifier()
        XCTAssertTrue(taskId.hasPrefix(bundleId + DownloadSessionIdentifiers.continuedProcessingSuffix))
        XCTAssertEqual(
            DownloadSessionIdentifiers.continuedProcessingPermittedIdentifierPattern(),
            bundleId + DownloadSessionIdentifiers.continuedProcessingSuffix + "*"
        )
    }
}

private final class SynchronousFinishDelegate: NSObject, URLSessionDownloadDelegate {
    var finishCallCount = 0
    var locationExistedAtFinish = false

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        finishCallCount += 1
        locationExistedAtFinish = FileManager.default.fileExists(atPath: location.path)
    }
}

final class DownloadBackgroundSessionManagerTests: XCTestCase {
    override func tearDown() {
        DownloadBackgroundSessionManager.forceProductionRegistrationQueueForTests = false
        DownloadBackgroundSessionManager.deferredHandlerFallbackIntervalForTests = 20
        DownloadBackgroundSessionManager.shared.resetSessionManagerStateForTests()
        super.tearDown()
    }

    func testRegisteredDelegateReceivesFinishSynchronouslyBeforeCallbackReturns() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.warmUp()
        let delegate = SynchronousFinishDelegate()
        manager.register(downloadDelegate: delegate)

        let location = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorDownloaderFinishSync-\(UUID().uuidString)")
        try? Data("payload".utf8).write(to: location)
        defer { try? FileManager.default.removeItem(at: location) }

        guard let session = manager.foregroundCapableSession else {
            XCTFail("foregroundCapableSession missing")
            return
        }
        let task = session.downloadTask(with: URL(string: "https://example.invalid/finish-sync")!)
        manager.urlSession(session, downloadTask: task, didFinishDownloadingTo: location)

        XCTAssertEqual(delegate.finishCallCount, 1)
        XCTAssertTrue(delegate.locationExistedAtFinish)
    }

    func testRegisterUsesDelegateQueueInProductionPath() {
        DownloadBackgroundSessionManager.forceProductionRegistrationQueueForTests = true
        let manager = DownloadBackgroundSessionManager.shared
        manager.resetSessionManagerStateForTests()
        manager.warmUp()

        let queueEntered = expectation(description: "delegate queue blocked")
        let releaseQueue = DispatchSemaphore(value: 0)
        manager.delegateQueueForTests.addOperation {
            queueEntered.fulfill()
            releaseQueue.wait()
        }
        wait(for: [queueEntered], timeout: 1)

        let delegate = SynchronousFinishDelegate()
        manager.register(downloadDelegate: delegate)
        XCTAssertFalse(
            manager.hasRegisteredDownloadDelegateForTests,
            "register must enqueue on delegateQueue, not run on the caller"
        )

        releaseQueue.signal()
        let registrationFinished = expectation(description: "registration finished")
        manager.delegateQueueForTests.addOperation {
            registrationFinished.fulfill()
        }
        wait(for: [registrationFinished], timeout: 1)
        XCTAssertTrue(manager.hasRegisteredDownloadDelegateForTests)
    }

    func testStagedFinishSurvivesEarlyFlushUntilRegister() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.resetSessionManagerStateForTests()
        manager.warmUp()

        let tempURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorDownloaderStaged-\(UUID().uuidString)")
        try? Data("staged-payload".utf8).write(to: tempURL)
        defer { try? FileManager.default.removeItem(at: tempURL) }

        guard let session = manager.mainSession else {
            XCTFail("mainSession missing")
            return
        }
        let task = session.downloadTask(with: URL(string: "https://example.invalid/staged-finish")!)
        manager.urlSession(session, downloadTask: task, didFinishDownloadingTo: tempURL)
        XCTAssertGreaterThan(manager.pendingFinishCountForTests, 0)

        var appDelegateCallCount = 0
        let appDelegateCompletion = expectation(description: "AppDelegate completion deferred")
        manager.storeBackgroundEventsCompletionHandler({
            appDelegateCallCount += 1
            appDelegateCompletion.fulfill()
        }, for: DownloadSessionIdentifiers.main)
        manager.urlSessionDidFinishEvents(forBackgroundURLSession: session)

        let earlyFlushCompleted = expectation(description: "early flush on delegate queue")
        manager.delegateQueueForTests.addOperation {
            earlyFlushCompleted.fulfill()
        }
        wait(for: [earlyFlushCompleted], timeout: 1)

        let mainQueueDrained = expectation(description: "main queue drained")
        DispatchQueue.main.async { mainQueueDrained.fulfill() }
        wait(for: [mainQueueDrained], timeout: 1)

        let delegate = SynchronousFinishDelegate()
        XCTAssertEqual(delegate.finishCallCount, 0)
        XCTAssertEqual(appDelegateCallCount, 0, "AppDelegate handler must not run before register")
        XCTAssertGreaterThan(manager.pendingFinishCountForTests, 0, "early flush must not drop staged finishes")

        manager.register(downloadDelegate: delegate)

        XCTAssertEqual(delegate.finishCallCount, 1)
        XCTAssertTrue(delegate.locationExistedAtFinish)
        XCTAssertEqual(manager.pendingFinishCountForTests, 0)
        wait(for: [appDelegateCompletion], timeout: 1)
        XCTAssertEqual(appDelegateCallCount, 1, "AppDelegate handler must run exactly once after register")
    }

    func testStoredHandlerRunsOnceAcrossRepeatedFinishEvents() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.resetSessionManagerStateForTests()
        manager.warmUp()
        var handlerCallCount = 0
        let handlerCalled = expectation(description: "handler called once")
        manager.urlSessionDidFinishEvents(forBackgroundURLSession: manager.mainSession)
        manager.storeBackgroundEventsCompletionHandler({
            handlerCallCount += 1
            handlerCalled.fulfill()
        }, for: DownloadSessionIdentifiers.main)
        let firstRound = expectation(description: "first handler flush")
        manager.delegateQueueForTests.addOperation { firstRound.fulfill() }
        wait(for: [handlerCalled, firstRound], timeout: 1)
        XCTAssertEqual(handlerCallCount, 1)
        let secondRound = expectation(description: "second finish events")
        manager.urlSessionDidFinishEvents(forBackgroundURLSession: manager.mainSession)
        manager.delegateQueueForTests.addOperation { secondRound.fulfill() }
        wait(for: [secondRound], timeout: 1)
        XCTAssertEqual(handlerCallCount, 1)
    }

    func testDeferredHandlerFallbackRunsOnceWhenPluginNeverRegisters() {
        DownloadBackgroundSessionManager.deferredHandlerFallbackIntervalForTests = 0.05
        let manager = DownloadBackgroundSessionManager.shared
        manager.resetSessionManagerStateForTests()
        manager.warmUp()

        guard let session = manager.mainSession else {
            XCTFail("mainSession missing")
            return
        }
        let tempURL = FileManager.default.temporaryDirectory.appendingPathComponent("CapacitorDownloaderFallback-\(UUID().uuidString)")
        try? Data("fallback".utf8).write(to: tempURL)
        defer { try? FileManager.default.removeItem(at: tempURL) }
        let task = session.downloadTask(with: URL(string: "https://example.invalid/fallback")!)
        manager.urlSession(session, downloadTask: task, didFinishDownloadingTo: tempURL)

        var fallbackCallCount = 0
        let fallbackRan = expectation(description: "fallback handler")
        manager.storeBackgroundEventsCompletionHandler({
            fallbackCallCount += 1
            fallbackRan.fulfill()
        }, for: DownloadSessionIdentifiers.main)
        manager.urlSessionDidFinishEvents(forBackgroundURLSession: session)
        let earlyFlushCompleted = expectation(description: "early flush")
        manager.delegateQueueForTests.addOperation { earlyFlushCompleted.fulfill() }
        wait(for: [earlyFlushCompleted], timeout: 1)
        XCTAssertGreaterThan(manager.pendingFinishCountForTests, 0)

        wait(for: [fallbackRan], timeout: 1)
        XCTAssertEqual(fallbackCallCount, 1)
        XCTAssertGreaterThan(manager.pendingFinishCountForTests, 0, "staged events must survive fallback")
    }

    func testRegisterBeforeFallbackPreventsDoubleAppDelegateHandler() {
        DownloadBackgroundSessionManager.deferredHandlerFallbackIntervalForTests = 0.2
        let manager = DownloadBackgroundSessionManager.shared
        manager.resetSessionManagerStateForTests()
        manager.warmUp()

        guard let session = manager.mainSession else {
            XCTFail("mainSession missing")
            return
        }
        let tempURL = FileManager.default.temporaryDirectory.appendingPathComponent("CapacitorDownloaderRegisterFirst-\(UUID().uuidString)")
        try? Data("reg-first".utf8).write(to: tempURL)
        defer { try? FileManager.default.removeItem(at: tempURL) }
        let task = session.downloadTask(with: URL(string: "https://example.invalid/register-first")!)
        manager.urlSession(session, downloadTask: task, didFinishDownloadingTo: tempURL)

        var handlerCallCount = 0
        let handlerCalled = expectation(description: "handler after register")
        manager.storeBackgroundEventsCompletionHandler({
            handlerCallCount += 1
            handlerCalled.fulfill()
        }, for: DownloadSessionIdentifiers.main)
        manager.urlSessionDidFinishEvents(forBackgroundURLSession: session)
        let earlyFlushCompleted = expectation(description: "early flush")
        manager.delegateQueueForTests.addOperation { earlyFlushCompleted.fulfill() }
        wait(for: [earlyFlushCompleted], timeout: 1)

        manager.register(downloadDelegate: SynchronousFinishDelegate())
        wait(for: [handlerCalled], timeout: 1)
        XCTAssertEqual(handlerCallCount, 1)

        let fallbackGrace = expectation(description: "fallback window elapsed")
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
            fallbackGrace.fulfill()
        }
        wait(for: [fallbackGrace], timeout: 1)
        XCTAssertEqual(handlerCallCount, 1)
    }

    func testWarmUpCreatesDistinctBackgroundSessions() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.warmUp()
        XCTAssertNotNil(manager.mainSession)
        XCTAssertNotNil(manager.wifiOnlySession)
        XCTAssertNotEqual(
            manager.mainSession.configuration.identifier,
            manager.wifiOnlySession.configuration.identifier
        )
        XCTAssertEqual(manager.mainSession.configuration.identifier, DownloadSessionIdentifiers.main)
        XCTAssertEqual(manager.wifiOnlySession.configuration.identifier, DownloadSessionIdentifiers.wifiOnly)
    }

    func testWarmUpIsIdempotent() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.warmUp()
        let main = manager.mainSession
        manager.warmUp()
        XCTAssertTrue(main === manager.mainSession)
    }

    func testBackgroundEventsCompletionHandlerRunsForKnownSession() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.warmUp()
        let expectation = expectation(description: "completion handler")
        manager.storeBackgroundEventsCompletionHandler({ expectation.fulfill() }, for: DownloadSessionIdentifiers.main)
        manager.urlSessionDidFinishEvents(forBackgroundURLSession: manager.mainSession)
        wait(for: [expectation], timeout: 2)
    }

    func testBackgroundEventsCompletionHandlerRunsWhenStoredAfterFinishEvents() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.warmUp()
        let expectation = expectation(description: "late stored handler")
        manager.urlSessionDidFinishEvents(forBackgroundURLSession: manager.mainSession)
        manager.storeBackgroundEventsCompletionHandler({ expectation.fulfill() }, for: DownloadSessionIdentifiers.main)
        wait(for: [expectation], timeout: 2)
    }

    func testCompletionTextRequiresMatchingGenerationAfterRestore() {
        let idDefaults = UserDefaults(suiteName: "CapacitorDownloaderRelaunchGenerationTests")!
        idDefaults.removePersistentDomain(forName: "CapacitorDownloaderRelaunchGenerationTests")
        let textDefaults = UserDefaults(suiteName: "CapacitorDownloaderRelaunchTextTests")!
        textDefaults.removePersistentDomain(forName: "CapacitorDownloaderRelaunchTextTests")

        let idStore = DownloadIdGenerationStore(defaults: idDefaults)
        idStore.setGeneration(4, forDownloadId: "episode")
        let textStore = DownloadCompletedNotificationStore(defaults: textDefaults)
        textStore.setText("Done", for: "episode", generation: 4)

        let restoredGenerations = DownloadIdGenerationStore(defaults: idDefaults).allGenerations()
        XCTAssertEqual(restoredGenerations["episode"], 4)
        XCTAssertNil(textStore.takeText(for: "episode", generation: 3))
        XCTAssertEqual(textStore.takeText(for: "episode", generation: 4), "Done")

        idDefaults.removePersistentDomain(forName: "CapacitorDownloaderRelaunchGenerationTests")
        textDefaults.removePersistentDomain(forName: "CapacitorDownloaderRelaunchTextTests")
    }

    func testSessionSelectionRespectsCellularPreference() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.warmUp()
        XCTAssertTrue(manager.session(allowsCellularAccess: true, preferForegroundCapable: false) === manager.mainSession)
        XCTAssertTrue(manager.session(allowsCellularAccess: false, preferForegroundCapable: false) === manager.wifiOnlySession)
        XCTAssertTrue(manager.session(allowsCellularAccess: true, preferForegroundCapable: true) === manager.foregroundCapableSession)
    }
}

final class CapacitorDownloaderLifecycleTests: XCTestCase {
    func testIgnoresUnknownBackgroundSessionIdentifier() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.warmUp()
        let expectation = expectation(description: "unknown session completes immediately")
        CapacitorDownloaderLifecycle.handleEventsForBackgroundURLSession(
            identifier: "com.example.other",
            completionHandler: { expectation.fulfill() }
        )
        wait(for: [expectation], timeout: 1)
    }

    func testStoresCompletionHandlerForPluginSession() {
        let manager = DownloadBackgroundSessionManager.shared
        manager.warmUp()
        let routed = expectation(description: "plugin session handler")
        CapacitorDownloaderLifecycle.handleEventsForBackgroundURLSession(
            identifier: DownloadSessionIdentifiers.main,
            completionHandler: { routed.fulfill() }
        )
        manager.urlSessionDidFinishEvents(forBackgroundURLSession: manager.mainSession)
        wait(for: [routed], timeout: 2)
    }
}

final class DownloadHTTPValidatorTests: XCTestCase {
    func testSuccessfulStatusCodes() {
        XCTAssertTrue(DownloadHTTPValidator.isSuccessfulStatusCode(200))
        XCTAssertTrue(DownloadHTTPValidator.isSuccessfulStatusCode(204))
        XCTAssertTrue(DownloadHTTPValidator.isSuccessfulStatusCode(299))
    }

    func testNonSuccessfulStatusCodesAreRejected() {
        XCTAssertFalse(DownloadHTTPValidator.isSuccessfulStatusCode(199))
        XCTAssertFalse(DownloadHTTPValidator.isSuccessfulStatusCode(404))
        XCTAssertFalse(DownloadHTTPValidator.isSuccessfulStatusCode(500))
    }
}

final class DownloadRetryBudgetStoreTests: XCTestCase {
    private var defaults: UserDefaults!
    private var store: DownloadRetryBudgetStore!

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "CapacitorDownloaderRetryBudgetTests")!
        defaults.removePersistentDomain(forName: "CapacitorDownloaderRetryBudgetTests")
        store = DownloadRetryBudgetStore(defaults: defaults)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: "CapacitorDownloaderRetryBudgetTests")
        super.tearDown()
    }

    func testSetRemoveAndRestore() {
        let budget = DownloadConnectionRetry.Budget(remainingRetries: 2, connectionFailureCount: 1)
        store.setBudget(budget, for: "episode")
        XCTAssertEqual(store.allBudgets()["episode"]?.remainingRetries, 2)
        store.removeBudget(for: "episode")
        XCTAssertNil(store.allBudgets()["episode"])
    }
}

final class DownloadForegroundRetryRegistrationTests: XCTestCase {
    func testPausedBatchRetryReplacementStaysSuspended() {
        let plugin = CapacitorDownloaderPlugin()
        guard let childId = plugin.testing_preparePausedBatchChild(
            batchId: "bundle",
            fileCount: 1,
            fileIndex: 0
        ) else {
            XCTFail("expected paused batch child")
            return
        }
        plugin.testing_setRetryBudget(downloadId: childId, retries: 2)
        let session = DownloadBackgroundSessionManager.shared.session(
            allowsCellularAccess: true,
            preferForegroundCapable: false
        )
        let retryTask = session.downloadTask(with: URL(string: "https://example.com/file.bin")!)
        retryTask.taskDescription = childId
        let registered = plugin.testing_registerAndResumeRetryTask(
            downloadId: childId,
            retryTask: retryTask,
            session: session,
            generation: 1
        )
        XCTAssertTrue(registered)
        XCTAssertTrue(plugin.hasRegisteredTask(id: childId))
        XCTAssertEqual(retryTask.state, .suspended)
    }

    func testPausedStandaloneForegroundRetryStaysSuspendedAfterDelay() {
        let plugin = CapacitorDownloaderPlugin()
        let downloadId = "standalone-pause"
        plugin.testing_setRetryBudget(downloadId: downloadId, retries: 2)
        let session = DownloadBackgroundSessionManager.shared.session(
            allowsCellularAccess: true,
            preferForegroundCapable: true
        )
        let retryTask = session.downloadTask(with: URL(string: "https://example.com/file.bin")!)
        retryTask.taskDescription = downloadId
        XCTAssertTrue(
            plugin.testing_registerPendingForegroundRetry(
                downloadId: downloadId,
                retryTask: retryTask,
                session: session,
                generation: 1,
                delay: 3600
            )
        )
        plugin.testing_setForegroundRetryPaused(downloadId: downloadId)
        plugin.testing_resumePendingForegroundRetryIfCurrent(downloadId: downloadId, retryTask: retryTask)
        XCTAssertEqual(retryTask.state, .suspended)
    }

    func testForegroundRetryStaysRegisteredWhileDelayPending() {
        let plugin = CapacitorDownloaderPlugin()
        let downloadId = "episode"
        plugin.testing_setRetryBudget(downloadId: downloadId, retries: 2)
        let session = DownloadBackgroundSessionManager.shared.session(
            allowsCellularAccess: true,
            preferForegroundCapable: true
        )
        let retryTask = session.downloadTask(with: URL(string: "https://example.com/file.bin")!)
        retryTask.taskDescription = downloadId
        XCTAssertTrue(
            plugin.testing_registerPendingForegroundRetry(
                downloadId: downloadId,
                retryTask: retryTask,
                session: session,
                generation: 1,
                delay: 3600
            )
        )
        XCTAssertTrue(plugin.hasRegisteredTask(id: downloadId))
        XCTAssertTrue(plugin.testing_hasPendingForegroundRetry(downloadId: downloadId))
    }

    func testContinuedProcessingExpiryCancelsPendingForegroundRetry() {
        let plugin = CapacitorDownloaderPlugin()
        let downloadId = "episode"
        plugin.testing_setRetryBudget(downloadId: downloadId, retries: 2)
        let session = DownloadBackgroundSessionManager.shared.session(
            allowsCellularAccess: true,
            preferForegroundCapable: true
        )
        let retryTask = session.downloadTask(with: URL(string: "https://example.com/file.bin")!)
        retryTask.taskDescription = downloadId
        XCTAssertTrue(
            plugin.testing_registerPendingForegroundRetry(
                downloadId: downloadId,
                retryTask: retryTask,
                session: session,
                generation: 1,
                delay: 3600
            )
        )
        plugin.testing_cancelDownloadFromContinuedProcessingExpiry(downloadId: downloadId)
        XCTAssertFalse(plugin.hasRegisteredTask(id: downloadId))
        XCTAssertFalse(plugin.testing_hasPendingForegroundRetry(downloadId: downloadId))
    }
}

final class DownloadConnectionRetryTests: XCTestCase {
    func testRetryableUrlErrorCodes() {
        let timeout = NSError(domain: NSURLErrorDomain, code: URLError.timedOut.rawValue)
        let lost = NSError(domain: NSURLErrorDomain, code: URLError.networkConnectionLost.rawValue)
        let offline = NSError(domain: NSURLErrorDomain, code: URLError.notConnectedToInternet.rawValue)
        let dns = NSError(domain: NSURLErrorDomain, code: URLError.dnsLookupFailed.rawValue)
        let http = NSError(domain: NSURLErrorDomain, code: URLError.badURL.rawValue)

        XCTAssertTrue(DownloadConnectionRetry.isRetryableConnectionError(timeout))
        XCTAssertTrue(DownloadConnectionRetry.isRetryableConnectionError(lost))
        XCTAssertTrue(DownloadConnectionRetry.isRetryableConnectionError(offline))
        XCTAssertTrue(DownloadConnectionRetry.isRetryableConnectionError(dns))
        XCTAssertFalse(DownloadConnectionRetry.isRetryableConnectionError(http))
    }

    func testDelayScalesWithFailureCount() {
        XCTAssertEqual(5, DownloadConnectionRetry.delaySeconds(afterConnectionFailureCount: 1))
        XCTAssertEqual(10, DownloadConnectionRetry.delaySeconds(afterConnectionFailureCount: 2))
        XCTAssertEqual(DownloadConnectionRetry.maxRetryDelaySeconds, DownloadConnectionRetry.delaySeconds(afterConnectionFailureCount: 121))
    }

    func testNormalizeRetries() {
        XCTAssertEqual(0, DownloadConnectionRetry.normalizeRetries(nil))
        XCTAssertEqual(3, DownloadConnectionRetry.normalizeRetries(3))
    }
}
