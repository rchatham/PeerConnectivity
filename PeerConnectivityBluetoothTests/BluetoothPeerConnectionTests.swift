//
//  BluetoothPeerConnectionTests.swift
//  PeerConnectivity
//
//  Created by Reid Chatham on 11/18/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

import XCTest
import PeerConnectivity
@testable import PeerConnectivityBluetooth

@available(iOS 13.0, macOS 10.15, *)
final class BluetoothPeerConnectionTests : XCTestCase {

    // MARK: - Connection pairs

    func testFramesCrossSmallBuffersInBothDirectionsInOrder() {
        // A 7-byte buffer forces every frame to be written in pieces and read in pieces.
        let (first, second) = makeConnectionPair(bufferSize: 7)
        let large = PeerNetworkFrame(kind: .data, payload: Data((0..<4096).map { UInt8($0 % 251) }))
        let outbound = [
            PeerNetworkFrame(kind: .handshake, payload: Data("hello".utf8)),
            large,
            PeerNetworkFrame(kind: .admitted, payload: Data()),
        ]
        let inbound = [PeerNetworkFrame(kind: .data, payload: Data("reply".utf8))]

        let secondReceived = FrameRecorder(expecting: outbound.count, description: "second receives")
        let firstReceived = FrameRecorder(expecting: inbound.count, description: "first receives")
        first.start(onFrame: firstReceived.record, onClose: {})
        second.start(onFrame: secondReceived.record, onClose: {})

        let processed = expectation(description: "every frame fully written")
        processed.expectedFulfillmentCount = outbound.count + inbound.count
        outbound.forEach { frame in
            first.sendFrame(frame) { error in
                XCTAssertNil(error)
                processed.fulfill()
            }
        }
        inbound.forEach { frame in
            second.sendFrame(frame) { error in
                XCTAssertNil(error)
                processed.fulfill()
            }
        }

        wait(for: [processed, secondReceived.expectation, firstReceived.expectation], timeout: 5)
        XCTAssertEqual(secondReceived.frames, outbound)
        XCTAssertEqual(firstReceived.frames, inbound)
    }

    func testCancelClosesBothSidesOnceAndFailsUnfinishedWrites() {
        // Nobody reads the second connection's input, so the large frame cannot finish writing.
        let (first, second) = makeConnectionPair(bufferSize: 16)
        let firstClosed = expectation(description: "first reports close")
        let secondClosed = expectation(description: "second sees the remote close")
        first.start(onFrame: { _ in }, onClose: { firstClosed.fulfill() })

        let failedWrite = expectation(description: "unfinished write fails")
        first.sendFrame(PeerNetworkFrame(kind: .data, payload: Data(count: 1024))) { error in
            XCTAssertEqual((error as? POSIXError)?.code, .ENOTCONN)
            failedWrite.fulfill()
        }
        first.cancel()
        first.cancel()
        wait(for: [failedWrite, firstClosed], timeout: 5)

        second.start(onFrame: { _ in }, onClose: { secondClosed.fulfill() })
        wait(for: [secondClosed], timeout: 5)

        let sendAfterClose = expectation(description: "send after close fails")
        first.sendFrame(PeerNetworkFrame(kind: .data, payload: Data())) { error in
            XCTAssertEqual((error as? POSIXError)?.code, .ENOTCONN)
            sendAfterClose.fulfill()
        }
        wait(for: [sendAfterClose], timeout: 5)
    }

    func testCancelBeforeStartStillReportsClose() {
        let (first, _) = makeConnectionPair(bufferSize: 16)
        let closed = expectation(description: "close reported at start")
        first.cancel()
        first.start(onFrame: { _ in XCTFail("no frames after cancel") }, onClose: { closed.fulfill() })
        wait(for: [closed], timeout: 5)
    }

    func testOversizedFrameFailsWithoutWriting() {
        let (first, _) = makeConnectionPair(bufferSize: 16)
        let oversized = PeerNetworkFrame(kind: .data, payload: Data(count: PeerNetworkFrame.maxPayloadLength + 1))
        var reportedError : Error?
        first.sendFrame(oversized) { reportedError = $0 }
        XCTAssertEqual((reportedError as? POSIXError)?.code, .EMSGSIZE)
    }

    // MARK: - Secured pairs

    func testPreSharedKeyPairExchangesFramesThroughSmallBuffers() {
        // 7-byte buffers split the handshake as well as every encrypted message.
        let (first, second) = makeConnectionPair(bufferSize: 7, security: .preSharedKey(Data("shared group key".utf8)))
        assertExchange(first, second)
        XCTAssertNil(first.peerCertificateChain)
    }

    func testCertificatePairExchangesFramesAndExposesVerifiedCertificates() throws {
        let alice = try PeerNetworkCertificateFixtures.identity(.alice)
        let bob = try PeerNetworkCertificateFixtures.identity(.bob)
        let (first, second) = makeConnectionPair(bufferSize: 512,
            security: .certificate(identity: alice), secondSecurity: .certificate(identity: bob))
        assertExchange(first, second)

        XCTAssertEqual(certificateData(first.peerCertificateChain), try PeerNetworkCertificateFixtures.certificateData(.bob))
        XCTAssertEqual(certificateData(second.peerCertificateChain), try PeerNetworkCertificateFixtures.certificateData(.alice))
    }

    func testMismatchedPreSharedKeysCloseBothSides() {
        let (first, second) = makeConnectionPair(bufferSize: 512,
            security: .preSharedKey(Data("one key".utf8)), secondSecurity: .preSharedKey(Data("another key".utf8)))
        assertBothClose(first, second)
    }

    func testMismatchedSecurityModesCloseBothSides() throws {
        let (first, second) = makeConnectionPair(bufferSize: 512,
            security: .preSharedKey(Data("group key".utf8)),
            secondSecurity: .certificate(identity: try PeerNetworkCertificateFixtures.identity(.bob)))
        assertBothClose(first, second)
    }

    // MARK: - Raw bytes from the remote side

    func testDecodesFramesCoalescedIntoOneWriteAndSplitAcrossWrites() {
        let remote = RawRemote()
        let frames = [
            PeerNetworkFrame(kind: .handshake, payload: Data("one".utf8)),
            PeerNetworkFrame(kind: .data, payload: Data("two".utf8)),
            PeerNetworkFrame(kind: .data, payload: Data("three".utf8)),
        ]
        let received = FrameRecorder(expecting: frames.count, description: "all frames decoded")
        remote.connection.start(onFrame: received.record, onClose: {})

        // Two whole frames in one write, then the third split mid-header and mid-payload.
        let third = frames[2].encoded()
        remote.write(frames[0].encoded() + frames[1].encoded() + third.prefix(3))
        remote.write(third.dropFirst(3).prefix(4))
        remote.write(third.dropFirst(7))

        wait(for: [received.expectation], timeout: 5)
        XCTAssertEqual(received.frames, frames)
    }

    func testInvalidFrameClosesConnection() {
        let remote = RawRemote()
        let closed = expectation(description: "invalid stream closes the connection")
        remote.connection.start(onFrame: { _ in XCTFail("no frame from an invalid stream") },
            onClose: { closed.fulfill() })

        remote.write(Data([0xFF, 0, 0, 0, 1, 0]))
        wait(for: [closed], timeout: 5)
    }

    func testRemoteCloseDeliversBufferedFramesThenReportsClose() {
        let remote = RawRemote()
        let frame = PeerNetworkFrame(kind: .data, payload: Data("last words".utf8))
        let received = FrameRecorder(expecting: 1, description: "frame sent before close arrives")
        let closed = expectation(description: "remote close reported")
        remote.connection.start(onFrame: received.record, onClose: { closed.fulfill() })

        remote.write(frame.encoded())
        remote.close()
        wait(for: [received.expectation, closed], timeout: 5, enforceOrder: true)
        XCTAssertEqual(received.frames, [frame])
    }

    // MARK: - Liveness

    func testQuietLinksStayOpenOnKeepalivesInEveryMode() {
        let liveness = BluetoothPeerConnection.Liveness(keepaliveInterval: 0.2, timeout: 0.8)
        for security in [PeerConnectionNetworkSecurity.unauthenticated, .preSharedKey(Data("group key".utf8))] {
            let (first, second) = makeConnectionPair(bufferSize: 64, security: security, liveness: liveness)
            let closes = CloseCounter()
            let received = FrameRecorder(expecting: 1, description: "a frame after the quiet spell")
            first.start(onFrame: { _ in }, onClose: closes.record)
            second.start(onFrame: received.record, onClose: closes.record)

            // Three timeouts with nothing to send but keepalives.
            Thread.sleep(forTimeInterval: 2.5)
            XCTAssertEqual(closes.count, 0, "\(security)")
            let frame = PeerNetworkFrame(kind: .data, payload: Data("still here".utf8))
            first.sendFrame(frame) { XCTAssertNil($0) }
            wait(for: [received.expectation], timeout: 5)
            XCTAssertEqual(received.frames, [frame])
        }
    }

    func testSilentPeerIsDroppedAfterTheTimeoutHavingBeenProbed() {
        // Like a suspended app: its system keeps the link open, but nothing comes back.
        let remote = RawRemote(liveness: BluetoothPeerConnection.Liveness(keepaliveInterval: 0.2, timeout: 0.6))
        let closed = expectation(description: "silent peer dropped")
        let started = ProcessInfo.processInfo.systemUptime
        var closedAfter : TimeInterval = 0
        remote.connection.start(onFrame: { _ in }, onClose: {
            closedAfter = ProcessInfo.processInfo.systemUptime - started
            closed.fulfill()
        })

        wait(for: [closed], timeout: 5)
        XCTAssertGreaterThanOrEqual(closedAfter, 0.6)
        let sent = remote.read(timeout: 1)
        XCTAssertFalse(sent.isEmpty, "keepalives went out before giving up")
        XCTAssertTrue(sent.allSatisfy { $0 == 0 }, "plaintext keepalives are empty messages")
    }

    func testVerdictKeepsAQuietLiveLinkAndDropsASilentPeerAfterTheTimeout() {
        let liveness = BluetoothPeerConnection.Liveness(keepaliveInterval: 10, timeout: 30)
        func verdict(_ now: TimeInterval, sent: TimeInterval, received: TimeInterval,
            unanswered: TimeInterval?) -> BluetoothPeerConnection.Liveness.Verdict {
            return liveness.verdict(now: now, lastSent: sent, lastReceived: received, unansweredSince: unanswered)
        }

        // On time: quiet for under an interval waits, then probes.
        XCTAssertEqual(verdict(5, sent: 0, received: 0, unanswered: nil), .wait)
        XCTAssertEqual(verdict(10, sent: 0, received: 0, unanswered: nil), .sendKeepalive)
        // A peer suspended after its last message at 0: probed at 10 and 20, dropped at 30.
        XCTAssertEqual(verdict(25, sent: 20, received: 0, unanswered: 10), .wait)
        XCTAssertEqual(verdict(30, sent: 20, received: 0, unanswered: 10), .close)
    }

    func testVerdictNeverDropsAPeerThisSideHasNotYetAsked() {
        let liveness = BluetoothPeerConnection.Liveness(keepaliveInterval: 10, timeout: 30)
        // This side's checks ran late (App Nap): 45 s pass with nothing sent. The peer gets a
        // keepalive and a full interval to answer before the link is closed.
        XCTAssertEqual(liveness.verdict(now: 45, lastSent: 0, lastReceived: 0, unansweredSince: nil), .sendKeepalive)
        XCTAssertEqual(liveness.verdict(now: 50, lastSent: 45, lastReceived: 0, unansweredSince: 45), .sendKeepalive)
        XCTAssertEqual(liveness.verdict(now: 55, lastSent: 45, lastReceived: 0, unansweredSince: 45), .close)
        // A live peer whose own timer is late still answers at once, which resets the window.
        XCTAssertEqual(liveness.verdict(now: 50, lastSent: 45, lastReceived: 46, unansweredSince: nil), .wait)
    }

    func testQuietSideAnswersAKeepaliveBeforeItsOwnTimerWould() {
        // Its own timer would first send at 2 s. A keepalive arriving at 1.2 s is answered at
        // once, so a peer whose timer runs late (App Nap) is still heard from.
        let remote = RawRemote(liveness: BluetoothPeerConnection.Liveness(keepaliveInterval: 2, timeout: 10))
        remote.connection.start(onFrame: { _ in XCTFail("a keepalive delivers no frame") }, onClose: {})
        Thread.sleep(forTimeInterval: 1.2)

        remote.writeRaw(Data([0, 0]))
        XCTAssertEqual(remote.read(timeout: 0.5), Data([0, 0]))
        remote.connection.cancel()
    }

    // MARK: - Helpers

    /// Two connections whose streams are joined by bound pairs of the given buffer size.
    /// The first opened the link, so it starts any handshake.
    private func makeConnectionPair(bufferSize: Int,
        security: PeerConnectionNetworkSecurity = .unauthenticated,
        secondSecurity: PeerConnectionNetworkSecurity? = nil,
        liveness: BluetoothPeerConnection.Liveness = .default) -> (BluetoothPeerConnection, BluetoothPeerConnection) {
        let (firstIn, secondOut) = makeBoundStreams(bufferSize: bufferSize)
        let (secondIn, firstOut) = makeBoundStreams(bufferSize: bufferSize)
        return (BluetoothPeerConnection(inputStream: firstIn, outputStream: firstOut,
                    direction: .outbound, security: security, liveness: liveness),
                BluetoothPeerConnection(inputStream: secondIn, outputStream: secondOut,
                    direction: .inbound, security: secondSecurity ?? security, liveness: liveness))
    }

    /// Sends frames each way before either handshake can have finished, then checks every
    /// frame arrives in order and fully written.
    private func assertExchange(_ first: BluetoothPeerConnection,
        _ second: BluetoothPeerConnection,
        file: StaticString = #filePath,
        line: UInt = #line) {
        let outbound = [
            PeerNetworkFrame(kind: .handshake, payload: Data("hello".utf8)),
            PeerNetworkFrame(kind: .data, payload: Data((0..<70_000).map { UInt8($0 % 251) })),
        ]
        let inbound = [PeerNetworkFrame(kind: .data, payload: Data("reply".utf8))]
        let secondReceived = FrameRecorder(expecting: outbound.count, description: "second receives")
        let firstReceived = FrameRecorder(expecting: inbound.count, description: "first receives")
        let processed = expectation(description: "every frame fully written")
        processed.expectedFulfillmentCount = outbound.count + inbound.count

        outbound.forEach { first.sendFrame($0) { XCTAssertNil($0, file: file, line: line); processed.fulfill() } }
        inbound.forEach { second.sendFrame($0) { XCTAssertNil($0, file: file, line: line); processed.fulfill() } }
        first.start(onFrame: firstReceived.record, onClose: {})
        second.start(onFrame: secondReceived.record, onClose: {})

        wait(for: [processed, secondReceived.expectation, firstReceived.expectation], timeout: 10)
        XCTAssertEqual(secondReceived.frames, outbound, file: file, line: line)
        XCTAssertEqual(firstReceived.frames, inbound, file: file, line: line)
    }

    /// Expects both sides to close without delivering a frame or completing a write.
    private func assertBothClose(_ first: BluetoothPeerConnection, _ second: BluetoothPeerConnection) {
        let closed = expectation(description: "both sides close")
        closed.expectedFulfillmentCount = 2
        let failedWrite = expectation(description: "held frame fails")
        first.sendFrame(PeerNetworkFrame(kind: .handshake, payload: Data("secret".utf8))) { error in
            XCTAssertEqual((error as? POSIXError)?.code, .ENOTCONN)
            failedWrite.fulfill()
        }
        first.start(onFrame: { _ in XCTFail("no frame without authentication") }, onClose: { closed.fulfill() })
        second.start(onFrame: { _ in XCTFail("no frame without authentication") }, onClose: { closed.fulfill() })
        wait(for: [closed, failedWrite], timeout: 10)
        XCTAssertNil(first.peerCertificateChain)
        XCTAssertNil(second.peerCertificateChain)
    }
}

/// A connection whose remote side is driven byte by byte from the test.
@available(iOS 13.0, macOS 10.15, *)
private final class RawRemote {
    let connection : BluetoothPeerConnection
    private let remoteOutput : OutputStream
    /// Kept alive even when unread: a bound pair signals its other end, and a freed end crashes
    /// inside Core Foundation.
    private let remoteInput : InputStream

    init(liveness: BluetoothPeerConnection.Liveness = .default) {
        let (connectionIn, remoteOut) = makeBoundStreams(bufferSize: 4096)
        let (remoteIn, connectionOut) = makeBoundStreams(bufferSize: 4096)
        connection = BluetoothPeerConnection(inputStream: connectionIn, outputStream: connectionOut,
            direction: .inbound, liveness: liveness)
        remoteOutput = remoteOut
        remoteInput = remoteIn
        remoteOutput.open()
    }

    /// Sends `bytes` as one plaintext message, the framing every Bluetooth link uses.
    func write<Bytes: DataProtocol>(_ bytes: Bytes) {
        let data = Data(bytes)
        writeRaw(Data([UInt8(data.count >> 8), UInt8(data.count & 0xFF)]) + data)
    }

    /// Bytes the connection has sent, returned as soon as any arrive or after `timeout`.
    func read(timeout: TimeInterval) -> Data {
        if remoteInput.streamStatus == .notOpen { remoteInput.open() }
        let deadline = Date().addingTimeInterval(timeout)
        while !remoteInput.hasBytesAvailable && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.01)
        }
        var bytes = Data()
        var buffer = [UInt8](repeating: 0, count: 4096)
        while remoteInput.hasBytesAvailable {
            let count = remoteInput.read(&buffer, maxLength: buffer.count)
            guard count > 0 else { break }
            bytes.append(contentsOf: buffer[0..<count])
        }
        return bytes
    }

    /// Writes synchronously; the bound buffer is large enough that every test write fits.
    func writeRaw(_ data: Data) {
        let written = data.withUnsafeBytes {
            remoteOutput.write($0.bindMemory(to: UInt8.self).baseAddress!, maxLength: data.count)
        }
        XCTAssertEqual(written, data.count)
    }

    func close() {
        remoteOutput.close()
    }
}

/// Counts `onClose` calls made on the stream thread.
private final class CloseCounter {
    private let lock = NSLock()
    private var storedCount = 0

    var count : Int {
        lock.lock(); defer { lock.unlock() }
        return storedCount
    }

    func record() {
        lock.lock()
        storedCount += 1
        lock.unlock()
    }
}

/// Collects frames on the connection's queue and fulfils once the expected number arrived.
private final class FrameRecorder {
    let expectation : XCTestExpectation
    private let lock = NSLock()
    private var storedFrames : [PeerNetworkFrame] = []

    var frames : [PeerNetworkFrame] {
        lock.lock(); defer { lock.unlock() }
        return storedFrames
    }

    init(expecting count: Int, description: String) {
        expectation = XCTestExpectation(description: description)
        expectation.expectedFulfillmentCount = count
        expectation.assertForOverFulfill = true
    }

    func record(_ frame: PeerNetworkFrame) {
        lock.lock()
        storedFrames.append(frame)
        lock.unlock()
        expectation.fulfill()
    }
}

private func certificateData(_ chain: [Any]?) -> Data? {
    guard let leaf = chain?.first else { return nil }
    return SecCertificateCopyData(leaf as! SecCertificate) as Data
}

private func makeBoundStreams(bufferSize: Int) -> (InputStream, OutputStream) {
    var input : InputStream?
    var output : OutputStream?
    Stream.getBoundStreams(withBufferSize: bufferSize, inputStream: &input, outputStream: &output)
    return (input!, output!)
}
