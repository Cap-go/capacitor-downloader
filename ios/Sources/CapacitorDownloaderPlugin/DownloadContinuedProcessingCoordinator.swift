import BackgroundTasks
import Foundation

internal final class DownloadContinuedProcessingTaskHandle {
    private let reportProgressHandler: (Double) -> Void
    private let completeHandler: (Bool) -> Void
    private let setExpirationHandlerBlock: (@escaping () -> Void) -> Void

    init(
        reportProgress: @escaping (Double) -> Void,
        complete: @escaping (Bool) -> Void,
        setExpirationHandler: @escaping (@escaping () -> Void) -> Void
    ) {
        self.reportProgressHandler = reportProgress
        self.completeHandler = complete
        self.setExpirationHandlerBlock = setExpirationHandler
    }

    func reportProgress(_ fraction: Double) {
        reportProgressHandler(fraction)
    }

    func complete(success: Bool) {
        completeHandler(success)
    }

    func setExpirationHandler(_ handler: @escaping () -> Void) {
        setExpirationHandlerBlock(handler)
    }
}

/// Optional iOS 26+ BGContinuedProcessingTask wrapper so progress stays visible while the device is locked.
final class DownloadContinuedProcessingCoordinator {
    static var permittedIdentifierPattern: String {
        DownloadSessionIdentifiers.continuedProcessingPermittedIdentifierPattern()
    }

    struct TaskKey: Hashable {
        let downloadId: String
        let generation: UInt64?
        let isBatch: Bool
    }

    struct Request {
        let title: String
        let subtitle: String?
    }

    fileprivate final class Submission {
        var finishedSuccess: Bool?
        var handle: DownloadContinuedProcessingTaskHandle?
    }

    internal typealias TestingSubmitHandler = (
        _ downloadId: String,
        _ generation: UInt64?,
        _ request: Request,
        _ launch: @escaping (DownloadContinuedProcessingTaskHandle) -> Void,
        _ fallback: @escaping () -> Void
    ) -> Void

    private let lock = NSLock()
    private var activeSubmissions: [TaskKey: Submission] = [:]

    var onDownloadExpired: ((String, UInt64?, Bool) -> Void)?
    internal var testingSubmitHandler: TestingSubmitHandler?

    func beginIfPossible(
        downloadId: String,
        request: Request?,
        onReady: @escaping (_ useForegroundCapableSession: Bool) -> Void
    ) {
        beginIfPossible(downloadId: downloadId, generation: nil, isBatch: false, request: request, onReady: onReady)
    }

    func beginIfPossible(
        downloadId: String,
        generation: UInt64?,
        isBatch: Bool = false,
        request: Request?,
        onReady: @escaping (_ useForegroundCapableSession: Bool) -> Void
    ) {
        guard let request else {
            onReady(false)
            return
        }

        let key = TaskKey(downloadId: downloadId, generation: generation, isBatch: isBatch)
        if let testingSubmitHandler = testingSubmitHandler {
            let submission = registerSubmission(for: key)
            let completeOnce = makeCompleteOnce(onReady)
            testingSubmitHandler(
                downloadId,
                generation,
                request,
                { [weak self] handle in
                    guard let self else {
                        handle.complete(success: false)
                        completeOnce(false)
                        return
                    }
                    completeOnce(self.activate(handle: handle, key: key, submission: submission))
                },
                { completeOnce(false) }
            )
            return
        }

        #if !targetEnvironment(macCatalyst)
        if #available(iOS 26.0, *) {
            let submission = registerSubmission(for: key)
            submitContinuedTask(key: key, submission: submission, request: request, onReady: onReady)
        } else {
            onReady(false)
        }
        #else
        onReady(false)
        #endif
    }

    func reportProgress(downloadId: String, fraction: Double) {
        reportProgress(downloadId: downloadId, generation: nil, isBatch: false, fraction: fraction)
    }

    func reportProgress(downloadId: String, generation: UInt64?, isBatch: Bool = false, fraction: Double) {
        let key = TaskKey(downloadId: downloadId, generation: generation, isBatch: isBatch)
        lock.lock()
        let handle = activeSubmissions[key]?.handle
        lock.unlock()
        handle?.reportProgress(fraction)
    }

    func finish(downloadId: String, success: Bool) {
        finish(downloadId: downloadId, generation: nil, isBatch: false, success: success)
    }

    func finish(downloadId: String, generation: UInt64?, isBatch: Bool = false, success: Bool) {
        let key = TaskKey(downloadId: downloadId, generation: generation, isBatch: isBatch)
        lock.lock()
        let submission = activeSubmissions.removeValue(forKey: key)
        var handle: DownloadContinuedProcessingTaskHandle?
        if let submission, submission.finishedSuccess == nil {
            submission.finishedSuccess = success
            handle = submission.handle
            submission.handle = nil
        }
        lock.unlock()
        handle?.complete(success: success)
    }

    internal func hasActiveSubmissionForTests(downloadId: String, generation: UInt64? = nil) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if let generation {
            return activeSubmissions.keys.contains {
                $0.downloadId == downloadId && $0.generation == generation
            }
        }
        return activeSubmissions.keys.contains { $0.downloadId == downloadId }
    }

    private func makeCompleteOnce(
        _ onReady: @escaping (_ useForegroundCapableSession: Bool) -> Void
    ) -> (_ useForeground: Bool) -> Void {
        let launchLock = NSLock()
        var completed = false
        return { useForeground in
            launchLock.lock()
            defer { launchLock.unlock() }
            if completed {
                return
            }
            completed = true
            onReady(useForeground)
        }
    }

    private func registerSubmission(for key: TaskKey) -> Submission {
        let submission = Submission()
        lock.lock()
        let replaced = activeSubmissions.updateValue(submission, forKey: key)
        var replacedHandle: DownloadContinuedProcessingTaskHandle?
        if let replaced, replaced.finishedSuccess == nil {
            replaced.finishedSuccess = false
            replacedHandle = replaced.handle
            replaced.handle = nil
        }
        lock.unlock()
        replacedHandle?.complete(success: false)
        return submission
    }

    private func discardSubmission(key: TaskKey, submission: Submission) {
        lock.lock()
        if activeSubmissions[key] === submission {
            activeSubmissions.removeValue(forKey: key)
        }
        var handle: DownloadContinuedProcessingTaskHandle?
        if submission.finishedSuccess == nil {
            submission.finishedSuccess = false
            handle = submission.handle
            submission.handle = nil
        }
        lock.unlock()
        handle?.complete(success: false)
    }

    private func activate(
        handle: DownloadContinuedProcessingTaskHandle,
        key: TaskKey,
        submission: Submission
    ) -> Bool {
        lock.lock()
        if let earlySuccess = submission.finishedSuccess {
            lock.unlock()
            handle.complete(success: earlySuccess)
            return false
        }
        submission.handle = handle
        let onExpired = onDownloadExpired
        lock.unlock()
        handle.setExpirationHandler { [weak self] in
            self?.handleExpiration(key: key, submission: submission, onExpired: onExpired)
        }
        return true
    }

    private func handleExpiration(
        key: TaskKey,
        submission: Submission,
        onExpired: ((String, UInt64?, Bool) -> Void)?
    ) {
        lock.lock()
        guard submission.finishedSuccess == nil else {
            lock.unlock()
            return
        }
        submission.finishedSuccess = false
        if activeSubmissions[key] === submission {
            activeSubmissions.removeValue(forKey: key)
        }
        let handle = submission.handle
        submission.handle = nil
        lock.unlock()
        onExpired?(key.downloadId, key.generation, key.isBatch)
        handle?.complete(success: false)
    }
}

#if !targetEnvironment(macCatalyst)
private extension DownloadContinuedProcessingCoordinator {
    @available(iOS 26.0, *)
    func makeTaskHandle(for continued: BGContinuedProcessingTask) -> DownloadContinuedProcessingTaskHandle {
        continued.progress.totalUnitCount = 1_000
        continued.progress.completedUnitCount = 0
        return DownloadContinuedProcessingTaskHandle(
            reportProgress: { fraction in
                let clamped = min(max(fraction, 0), 1)
                continued.progress.completedUnitCount = Int64(Double(1_000) * clamped)
            },
            complete: { success in
                continued.setTaskCompleted(success: success)
            },
            setExpirationHandler: { handler in
                continued.expirationHandler = handler
            }
        )
    }

    @available(iOS 26.0, *)
    func submitContinuedTask(
        key: TaskKey,
        submission: Submission,
        request: Request,
        onReady: @escaping (_ useForegroundCapableSession: Bool) -> Void
    ) {
        let identifier = DownloadSessionIdentifiers.continuedProcessingTaskIdentifier()
        let completeOnce = makeCompleteOnce(onReady)
        let fallback = DispatchWorkItem { completeOnce(false) }
        DispatchQueue.main.asyncAfter(deadline: .now() + 3, execute: fallback)

        let registered = BGTaskScheduler.shared.register(
            forTaskWithIdentifier: identifier,
            using: nil
        ) { [weak self] task in
            fallback.cancel()
            guard let continued = task as? BGContinuedProcessingTask else {
                task.setTaskCompleted(success: false)
                self?.discardSubmission(key: key, submission: submission)
                completeOnce(false)
                return
            }
            guard let self else {
                continued.setTaskCompleted(success: false)
                completeOnce(false)
                return
            }
            let handle = self.makeTaskHandle(for: continued)
            completeOnce(self.activate(handle: handle, key: key, submission: submission))
        }
        guard registered else {
            fallback.cancel()
            discardSubmission(key: key, submission: submission)
            completeOnce(false)
            return
        }

        let processingRequest = BGContinuedProcessingTaskRequest(
            identifier: identifier,
            title: request.title,
            subtitle: request.subtitle ?? ""
        )
        processingRequest.strategy = .fail
        do {
            try BGTaskScheduler.shared.submit(processingRequest)
        } catch {
            fallback.cancel()
            discardSubmission(key: key, submission: submission)
            completeOnce(false)
        }
    }
}
#endif
