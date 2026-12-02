//
//  PeerConnectionBackendTests.swift
//  PeerConnectivityTests
//
//  Created by Reid Chatham on 7/30/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

import XCTest
@testable import PeerConnectivity

private final class BackendSelectorMockSessionTransport : PeerSessionTransport {
    internal let peer : Peer
    internal var connectedPeers : [Peer] = []

    internal init(peer: Peer) {
        self.peer = peer
    }

    internal func startSession() {}

    internal func stopSession() {}

    internal func sendData(_ data: Data, toPeers peers: [Peer]) {}

    internal func sendData(_ data: Data, toPeers peers: [Peer], completion: @escaping ([Peer:Error]) -> Void) {
        completion([:])
    }

    internal func sendDataStream(_ streamName: String, toPeer peer: Peer) throws -> OutputStream {
        return OutputStream.toMemory()
    }

    internal func sendResourceAtURL(_ resourceURL: URL,
        withName name: String,
        toPeer peer: Peer,
        withCompletionHandler completion: ((Error?)->Void)?) -> Progress? {
        return nil
    }
}

private struct BackendSelectorFactoryHarness {
    internal var factory : PeerConnectionTransportFactory {
        return PeerConnectionTransportFactory(
            backend: .networkFramework,
            makeSession: { peer, _, _ in
                return BackendSelectorMockSessionTransport(peer: peer)
            },
            makeBrowser: { _, _, _ in
                return BackendSelectorNoOpBrowserTransport()
            },
            makeAdvertiser: { _, _, _, _ in
                return BackendSelectorNoOpAdvertiserTransport()
            },
            makeAdvertiserAssisstant: { _, _, _, _ in
                return BackendSelectorNoOpAdvertiserAssisstantTransport()
            }
        )
    }
}

private struct BackendSelectorNoOpBrowserTransport : PeerBrowserTransport {
    internal func invitePeer(_ peer: Peer, withContext context: Data?, timeout: TimeInterval) {}

    internal func startBrowsing() {}

    internal func stopBrowsing() {}
}

private struct BackendSelectorNoOpAdvertiserTransport : PeerAdvertiserTransport {
    internal func startAdvertising() {}

    internal func stopAdvertising() {}
}

private struct BackendSelectorNoOpAdvertiserAssisstantTransport : PeerAdvertiserAssisstantTransport {
    internal func startAdvertisingAssisstant() {}

    internal func stopAdvertisingAssisstant() {}
}

final class PeerConnectionBackendTests : XCTestCase {

    internal func testDefaultInitializerUsesMultipeerConnectivityBackend() {
        let manager = PeerConnectionManager(serviceType: "backend-default", displayName: "Local")

        XCTAssertEqual(manager.backend, .multipeerConnectivity)
        XCTAssertTrue(manager.isUsingMultipeerConnectivityTransport)
        XCTAssertFalse(manager.isUsingNetworkFrameworkTransport)
    }

    internal func testDefaultDisplayNameIsAValidNameReadWithoutAWait() {
        let started = Date()
        let name = PeerConnectionManager.defaultDisplayName
        XCTAssertLessThan(Date().timeIntervalSince(started), 0.5, "read locally, never from DNS")
        XCTAssertFalse(name.isEmpty)
        XCTAssertTrue(Peer.isValidDisplayName(Peer.sanitizedDisplayName(name)))
    }

    internal func testExplicitMultipeerBackendUsesMultipeerFactory() {
        let manager = PeerConnectionManager(serviceType: "backend-mc",
            displayName: "Local",
            backend: .multipeerConnectivity)

        XCTAssertEqual(manager.backend, .multipeerConnectivity)
        XCTAssertTrue(manager.isUsingMultipeerConnectivityTransport)
        XCTAssertFalse(manager.isUsingNetworkFrameworkTransport)
        XCTAssertNotNil(manager.multipeerSession)
        XCTAssertTrue(manager.availableMultipeerSession === manager.multipeerSession)
    }

    internal func testNetworkBackendUsesNetworkTransportFactoryWhenAvailable() {
        guard #available(iOS 13.0, macOS 10.15, *) else { return }

        let manager = PeerConnectionManager(serviceType: "backend-network",
            displayName: "Local",
            backend: .networkFramework)

        XCTAssertEqual(manager.backend, .networkFramework)
        XCTAssertEqual(manager.networkSecurity, .unauthenticated)
        XCTAssertFalse(manager.isUsingMultipeerConnectivityTransport)
        XCTAssertTrue(manager.isUsingNetworkFrameworkTransport)
        XCTAssertNil(manager.availableMultipeerSession)
    }

    internal func testManagersSanitizeDisplayNamesForBothBackends() {
        guard #available(iOS 13.0, macOS 10.15, *) else { return }

        let requestedDisplayName = String(repeating: "a", count: 40) + "👨‍👩‍👧‍👦" + "suffix"
        let expectedDisplayName = String(repeating: "a", count: 40)
        let multipeerManager = PeerConnectionManager(serviceType: "backend-mc-name",
            displayName: requestedDisplayName,
            backend: .multipeerConnectivity)
        let networkManager = PeerConnectionManager(serviceType: "backend-network-name",
            displayName: requestedDisplayName,
            backend: .networkFramework)

        XCTAssertEqual(multipeerManager.peer.displayName, expectedDisplayName)
        XCTAssertEqual(networkManager.peer.displayName, expectedDisplayName)
        XCTAssertTrue(Peer.isValidDisplayName(multipeerManager.peer.displayName))
        XCTAssertTrue(Peer.isValidDisplayName(networkManager.peer.displayName))
    }

    internal func testNetworkBackendStoresPreSharedKeySecurityWhenAvailable() {
        guard #available(iOS 13.0, macOS 10.15, *) else { return }

        let security = PeerConnectionNetworkSecurity.preSharedKey(Data("test-secret".utf8))
        let manager = PeerConnectionManager(serviceType: "backend-network-psk",
            displayName: "Local",
            backend: .networkFramework,
            networkSecurity: security)

        XCTAssertEqual(manager.backend, .networkFramework)
        XCTAssertEqual(manager.networkSecurity, security)
        XCTAssertTrue(manager.isUsingNetworkFrameworkTransport)
    }

    internal func testMultipeerBackendIgnoresNetworkSecurityConfiguration() {
        let security = PeerConnectionNetworkSecurity.preSharedKey(Data("ignored-secret".utf8))
        let manager = PeerConnectionManager(serviceType: "backend-mc-sec",
            displayName: "Local",
            backend: .multipeerConnectivity,
            networkSecurity: security)

        XCTAssertEqual(manager.backend, .multipeerConnectivity)
        XCTAssertEqual(manager.networkSecurity, security)
        XCTAssertTrue(manager.isUsingMultipeerConnectivityTransport)
    }

    internal func testNetworkBackendAutomaticStartUsesNetworkFactoryWhenAvailable() {
        guard #available(iOS 13.0, macOS 10.15, *) else { return }

        let manager = PeerConnectionManager(serviceType: "backend-network-start",
            connectionType: .automatic,
            displayName: "Local",
            backend: .networkFramework)
        let expectation = self.expectation(description: "Network backend started")

        manager.listenOn({ event in
            switch event {
            case .started:
                expectation.fulfill()
            default: break
            }
        }, performListenerInBackground: true, withKey: "started")

        manager.start()

        waitForExpectations(timeout: 1)
        XCTAssertEqual(manager.backend, .networkFramework)
        XCTAssertTrue(manager.isUsingNetworkFrameworkTransport)

        manager.stop()
    }

    internal func testNetworkBackendInviteOnlyStartsWithoutAdvertiserAssistantUIWhenAvailable() {
        guard #available(iOS 13.0, macOS 10.15, *) else { return }

        let manager = PeerConnectionManager(serviceType: "backend-network-invite",
            connectionType: .inviteOnly,
            displayName: "Local",
            backend: .networkFramework)
        let expectation = self.expectation(description: "Network invite-only backend started")

        manager.listenOn({ event in
            switch event {
            case .started:
                expectation.fulfill()
            default: break
            }
        }, performListenerInBackground: true, withKey: "started")

        manager.start()

        waitForExpectations(timeout: 1)
        XCTAssertTrue(manager.isUsingNetworkFrameworkTransport)

        manager.stop()
    }

    internal func testCustomNonMultipeerFactoryReportsItsBackendWithoutExposingMultipeerSession() {
        let harness = BackendSelectorFactoryHarness()
        let manager = PeerConnectionManager(serviceType: "backend-custom-factory",
            displayName: "Local",
            transportFactory: harness.factory)

        XCTAssertEqual(manager.backend, .networkFramework)
        XCTAssertNil(manager.availableMultipeerSession)
        XCTAssertFalse(manager.isUsingMultipeerConnectivityTransport)
        XCTAssertFalse(manager.isUsingNetworkFrameworkTransport)
    }
}
