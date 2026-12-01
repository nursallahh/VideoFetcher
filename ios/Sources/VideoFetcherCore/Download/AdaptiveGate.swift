import Foundation

/// AIMD bağlantı kapısı (`HighSpeedDownloadManager.AdaptiveChannelGate` portu).
/// Yavaş başlangıçta her başarılı parça +4; ilk "yavaşla"dan sonra her 2 parçada +max/16; 429/503 ya da hata görülünce yarıya iner.
public final class AdaptiveGate: @unchecked Sendable {
    private let lock = NSLock()
    private let minLimit: Int
    private let maxLimit: Int
    private var limit: Int
    private var active = 0
    private var successStreak = 0
    private var slowStart = true
    private var lastCutNs: UInt64 = 0
    public let activeCount = AtomicInt()
    public let waiting = AtomicInt()

    /// Sırada bekleyenler (FIFO). Eskiden her bekleyen 20 ms'de bir uyanıp yoklardı: 1000+ parçalı bir bölümde saniyede
    /// on binlerce boş uyanma telefonda işlemciyi yiyip indirmeyi yavaşlatıyordu. Artık yer açılınca sıradaki uyandırılır.
    private var waiters: [(id: UInt64, cont: CheckedContinuation<Void, Error>)] = []
    private var nextId: UInt64 = 0
    private var cancelledIds = Set<UInt64>()

    public init(_ initial: Int, min: Int = 4, max: Int = 32) {
        minLimit = min; maxLimit = max
        limit = initial.clamped(min, max)
    }

    public var currentLimit: Int { lock.lock(); defer { lock.unlock() }; return limit }

    public func acquire() async throws {
        try Task.checkCancellation()
        lock.lock()
        if active < limit && waiters.isEmpty { active += 1; activeCount.increment(); lock.unlock(); return }
        nextId &+= 1
        let id = nextId
        lock.unlock()
        waiting.increment()
        defer { waiting.decrement() }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
                lock.lock()
                if cancelledIds.remove(id) != nil { lock.unlock(); c.resume(throwing: CancellationError()); return }
                if active < limit && waiters.isEmpty { active += 1; activeCount.increment(); lock.unlock(); c.resume(); return }
                waiters.append((id, c))
                lock.unlock()
            }
        } onCancel: {
            lock.lock()
            if let i = waiters.firstIndex(where: { $0.id == id }) {
                let w = waiters.remove(at: i)
                lock.unlock()
                w.cont.resume(throwing: CancellationError())
            } else {
                cancelledIds.insert(id)
                lock.unlock()
            }
        }
    }

    public func release() {
        lock.lock()
        if active > 0 { active -= 1; activeCount.decrement() }
        let ready = takeReady()
        lock.unlock()
        for c in ready { c.resume() }
    }

    /// Kilit altında: boş yer kadar bekleyeni sıradan alır.
    private func takeReady() -> [CheckedContinuation<Void, Error>] {
        var out: [CheckedContinuation<Void, Error>] = []
        while active < limit, !waiters.isEmpty {
            let w = waiters.removeFirst()
            active += 1; activeCount.increment()
            out.append(w.cont)
        }
        return out
    }

    public func reportSuccess(_ elapsedMs: Int64) {
        lock.lock()
        if elapsedMs > 30_000 { successStreak = 0; lock.unlock(); return }
        if slowStart { limit = min(maxLimit, limit + 4) }
        else {
            successStreak += 1
            if successStreak >= 2 && limit < maxLimit { limit = min(maxLimit, limit + Swift.max(2, maxLimit / 16)); successStreak = 0 }
        }
        let ready = takeReady()
        lock.unlock()
        for c in ready { c.resume() }
    }

    public func recentlyThrottled(_ ms: Int64) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return lastCutNs != 0 && DispatchTime.now().uptimeNanoseconds - lastCutNs < UInt64(ms) * 1_000_000
    }

    /// Aynı anda gelen onlarca 429/403 tek bir "yavaşla" sayılır: 300 ms içinde en çok bir kez yarıya iner.
    public func reportThrottle() {
        lock.lock(); defer { lock.unlock() }
        successStreak = 0; slowStart = false
        let now = DispatchTime.now().uptimeNanoseconds
        if lastCutNs != 0 && now - lastCutNs < 300_000_000 { return }
        lastCutNs = now
        limit = Swift.max(minLimit, limit / 2)
    }
}
