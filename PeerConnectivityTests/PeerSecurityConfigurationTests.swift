//
//  PeerSecurityConfigurationTests.swift
//  PeerConnectivityTests
//
//  Created by Reid Chatham on 6/3/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

import XCTest
import MultipeerConnectivity
@testable import PeerConnectivity

// MARK: - PeerSecurityConfigurationTests

class PeerSecurityConfigurationTests: XCTestCase {

    // MARK: - Configuration Tests

    func testDefaultSecurityConfigurationMapsToBackwardCompatibleValues() {
        let configuration = PeerSecurityConfiguration.default

        XCTAssertEqual(configuration.encryptionPreference, .optional)
        XCTAssertNil(configuration.securityIdentity)

        switch configuration.certificatePolicy {
        case .acceptAll:
            break
        default:
            XCTFail("Default certificate policy should accept all certificates")
        }
    }

    func testEncryptedSecurityConfigurationRequiresEncryption() {
        let configuration = PeerSecurityConfiguration.encrypted

        XCTAssertEqual(configuration.encryptionPreference, .required)
        XCTAssertNil(configuration.securityIdentity)

        switch configuration.certificatePolicy {
        case .acceptAll:
            break
        default:
            XCTFail("Encrypted convenience configuration should preserve accept-all certificate behavior")
        }
    }

    func testManagerStoresSecurityConfiguration() {
        let configuration = PeerSecurityConfiguration.encrypted
        let manager = PeerConnectionManager(serviceType: "security-test", securityConfiguration: configuration)

        XCTAssertEqual(manager.securityConfiguration.encryptionPreference, .required)
        XCTAssertNil(manager.securityConfiguration.securityIdentity)
        manager.stop()
    }

    func testManagerDefaultsToAcceptAllInvitationPolicy() {
        let manager = PeerConnectionManager(serviceType: "invite-default")

        switch manager.invitationPolicy {
        case .acceptAll:
            break
        default:
            XCTFail("Default invitation policy should accept all invitations")
        }
        manager.stop()
    }

    func testManagerStoresInvitationPolicy() {
        let manager = makeManager(invitationPolicy: .rejectAll)

        switch manager.invitationPolicy {
        case .rejectAll:
            break
        default:
            XCTFail("Manager should store the configured invitation policy")
        }
        manager.stop()
    }

    // MARK: - Certificate Policy Tests

    func testAcceptAllCertificatePolicyAcceptsMissingCertificate() {
        let manager = makeManager(policy: .acceptAll)
        let result = evaluateCertificatePolicy(manager: manager, certificate: nil)

        XCTAssertEqual(result, true)
        manager.stop()
    }

    func testRejectAllCertificatePolicyRejectsCertificate() {
        let manager = makeManager(policy: .rejectAll)
        let result = evaluateCertificatePolicy(manager: manager, certificate: ["certificate"])

        XCTAssertEqual(result, false)
        manager.stop()
    }

    func testRequireCertificatePolicyRejectsMissingCertificate() {
        let manager = makeManager(policy: .requireCertificate)
        let result = evaluateCertificatePolicy(manager: manager, certificate: nil)

        XCTAssertEqual(result, false)
        manager.stop()
    }

    func testRequireCertificatePolicyRejectsEmptyCertificate() {
        let manager = makeManager(policy: .requireCertificate)
        let result = evaluateCertificatePolicy(manager: manager, certificate: [])

        XCTAssertEqual(result, false)
        manager.stop()
    }

    func testRequireCertificatePolicyAcceptsPresentCertificate() {
        let manager = makeManager(policy: .requireCertificate)
        let result = evaluateCertificatePolicy(manager: manager, certificate: ["certificate"])

        XCTAssertEqual(result, true)
        manager.stop()
    }

    func testCustomCertificatePolicyReceivesPeerAndCertificateAndControlsAcceptance() {
        var receivedPeer: Peer?
        var receivedCertificate: [Any]?
        let expectedCertificate: [Any] = ["certificate"]
        let manager = makeManager(policy: .custom { peer, certificate, handler in
            receivedPeer = peer
            receivedCertificate = certificate
            handler(false)
        })

        let result = evaluateCertificatePolicy(manager: manager, certificate: expectedCertificate)

        XCTAssertEqual(result, false)
        XCTAssertEqual(receivedPeer, manager.peer)
        XCTAssertEqual(receivedCertificate?.first as? String, "certificate")
        manager.stop()
    }

    func testCertificatePolicyStillEmitsCompatibilityEvent() async throws {
        let manager = makeManager(policy: .acceptAll)
        var result: Bool?
        var receivedPeer: Peer?
        var receivedCertificate: [Any]?
        let expectedCertificate: [Any] = ["certificate"]

        let certificateExpectation = expectation(description: "Certificate event received")
        certificateExpectation.assertForOverFulfill = false

        await manager.listenOnAsync({ event in
            switch event {
            case .receivedCertificate(let peer, let certificate, let handler):
                receivedPeer = peer
                receivedCertificate = certificate
                handler(false)
                certificateExpectation.fulfill()
            default: break
            }
        }, performListenerInBackground: true, withKey: "certificate-compatibility")

        manager.handleCertificate(peer: manager.peer, certificate: expectedCertificate) { accepted in
            result = accepted
        }
        await fulfillment(of: [certificateExpectation], timeout: 1)

        XCTAssertEqual(result, true)
        XCTAssertEqual(receivedPeer, manager.peer)
        XCTAssertEqual(receivedCertificate?.first as? String, "certificate")
        manager.stop()
    }

    // MARK: - Certificate Mode Fails Closed

    func testCertificateModeRejectsAcceptAllAndReportsPolicyRequired() throws {
        let manager = try makeCertificateModeManager(policy: .acceptAll)
        let reported = expectPolicyRequiredError(from: manager)

        XCTAssertEqual(evaluateCertificatePolicy(manager: manager, certificate: ["certificate"]), false)
        wait(for: [reported], timeout: 1)
        manager.stop()
    }

    func testCertificateModeRejectsRequireCertificateEvenWithChain() throws {
        let manager = try makeCertificateModeManager(policy: .requireCertificate)
        let reported = expectPolicyRequiredError(from: manager)

        XCTAssertEqual(evaluateCertificatePolicy(manager: manager, certificate: ["certificate"]), false)
        wait(for: [reported], timeout: 1)
        manager.stop()
    }

    func testCertificateModeRejectsDefaultAndEncryptedConfigurations() throws {
        for configuration in [PeerSecurityConfiguration.default, .encrypted] {
            let manager = try makeCertificateModeManager(policy: configuration.certificatePolicy)
            XCTAssertEqual(evaluateCertificatePolicy(manager: manager, certificate: ["certificate"]), false)
            manager.stop()
        }
    }

    func testCertificateModeAcceptsExplicitCustomDecisionWithoutError() throws {
        let manager = try makeCertificateModeManager(policy: .custom { _, _, decide in decide(true) })
        let noError = expectation(description: "no policy error")
        noError.isInverted = true
        manager.listenOn({ event in
            if case .error = event { noError.fulfill() }
        }, withKey: "no-error")

        XCTAssertEqual(evaluateCertificatePolicy(manager: manager, certificate: ["certificate"]), true)
        wait(for: [noError], timeout: 0.3)
        manager.stop()
    }

    func testMultipeerBackendKeepsAcceptAllWhenNetworkSecurityIsCertificate() throws {
        // networkSecurity is ignored by MultipeerConnectivity, so historical behavior is kept.
        let manager = PeerConnectionManager(serviceType: "sec-mc-cert",
            securityConfiguration: .default,
            backend: .multipeerConnectivity,
            networkSecurity: .certificate(identity: try PeerNetworkCertificateFixtures.identity(.alice)))

        XCTAssertFalse(manager.requiresExplicitCertificateTrust)
        XCTAssertEqual(evaluateCertificatePolicy(manager: manager, certificate: nil), true)
        manager.stop()
    }

    func testPreSharedKeyNetworkModeDoesNotRequireExplicitCertificateTrust() {
        let manager = PeerConnectionManager(serviceType: "sec-nw-psk",
            backend: .networkFramework,
            networkSecurity: .preSharedKey(Data("group key".utf8)))

        XCTAssertFalse(manager.requiresExplicitCertificateTrust)
        manager.stop()
    }

    // MARK: - Invitation Policy Tests

    func testAcceptAllInvitationPolicyAcceptsInvitation() {
        let manager = makeManager(invitationPolicy: .acceptAll)
        let result = evaluateInvitationPolicy(manager: manager, context: nil)

        XCTAssertEqual(result, true)
        manager.stop()
    }

    func testRejectAllInvitationPolicyRejectsInvitation() {
        let manager = makeManager(invitationPolicy: .rejectAll)
        let result = evaluateInvitationPolicy(manager: manager, context: nil)

        XCTAssertEqual(result, false)
        manager.stop()
    }

    func testAutomaticAcceptAllInvitationPolicyStillEmitsCompatibilityEvent() async throws {
        let manager = makeManager(invitationPolicy: .acceptAll)
        var result: Bool?
        var receivedPeer: Peer?
        let expectedContext = "automatic".data(using: .utf8)

        let invitationExpectation = expectation(description: "Invitation event received")
        invitationExpectation.assertForOverFulfill = false

        await manager.listenOnAsync({ event in
            switch event {
            case .receivedInvitation(let peer, let context, let invitationHandler):
                receivedPeer = peer
                XCTAssertEqual(context, expectedContext)
                invitationHandler(false)
                invitationExpectation.fulfill()
            default: break
            }
        }, performListenerInBackground: true, withKey: "automatic-invitation-compatibility")

        manager.handleInvitation(peer: manager.peer, context: expectedContext) { accepted in
            result = accepted
        }
        await fulfillment(of: [invitationExpectation], timeout: 1)

        XCTAssertEqual(result, true)
        XCTAssertEqual(receivedPeer, manager.peer)
        manager.stop()
    }

    func testCustomInvitationPolicyReceivesPeerAndContextAndControlsAcceptance() {
        var receivedPeer: Peer?
        var receivedContext: Data?
        let expectedContext = "pairing".data(using: .utf8)
        let manager = makeManager(invitationPolicy: .custom { peer, context in
            receivedPeer = peer
            receivedContext = context
            return false
        })

        let result = evaluateInvitationPolicy(manager: manager, context: expectedContext)

        XCTAssertEqual(result, false)
        XCTAssertEqual(receivedPeer, manager.peer)
        XCTAssertEqual(receivedContext, expectedContext)
        manager.stop()
    }

    func testManualInvitationPolicyPreservesReceivedInvitationEvent() async throws {
        let manager = makeManager(invitationPolicy: .manual)
        var receivedPeer: Peer?
        var receivedContext: Data?
        let expectedContext = "manual".data(using: .utf8)

        let invitationExpectation = expectation(description: "Invitation event received")
        invitationExpectation.assertForOverFulfill = false

        await manager.listenOnAsync({ event in
            switch event {
            case .receivedInvitation(let peer, let context, let invitationHandler):
                receivedPeer = peer
                receivedContext = context
                invitationHandler(false)
                invitationExpectation.fulfill()
            default: break
            }
        }, performListenerInBackground: true, withKey: "manual-invitation")

        var result: Bool?
        manager.handleInvitation(peer: manager.peer, context: expectedContext) { accepted in
            result = accepted
        }
        await fulfillment(of: [invitationExpectation], timeout: 1)

        XCTAssertEqual(result, false)
        XCTAssertEqual(receivedPeer, manager.peer)
        XCTAssertEqual(receivedContext, expectedContext)
        manager.stop()
    }

    func testCustomConnectionTypePreservesReceivedInvitationEvent() async throws {
        let manager = makeManager(invitationPolicy: .acceptAll, connectionType: .custom)
        var receivedInvitation = false

        let invitationExpectation = expectation(description: "Invitation event received")
        invitationExpectation.assertForOverFulfill = false

        await manager.listenOnAsync({ event in
            switch event {
            case .receivedInvitation(_, _, let invitationHandler):
                receivedInvitation = true
                invitationHandler(false)
                invitationExpectation.fulfill()
            default: break
            }
        }, performListenerInBackground: true, withKey: "custom-invitation")

        var result: Bool?
        manager.handleInvitation(peer: manager.peer, context: nil) { accepted in
            result = accepted
        }
        await fulfillment(of: [invitationExpectation], timeout: 1)

        XCTAssertEqual(receivedInvitation, true)
        XCTAssertEqual(result, false)
        manager.stop()
    }

    // MARK: - Helper Methods

    /// Builds a manager with a specific certificate policy.
    private func makeManager(policy: PeerCertificatePolicy) -> PeerConnectionManager {
        let configuration = PeerSecurityConfiguration(
            encryptionPreference: .optional,
            securityIdentity: nil,
            certificatePolicy: policy
        )
        return PeerConnectionManager(
            serviceType: "sec-\(UUID().uuidString.prefix(8).lowercased())",
            securityConfiguration: configuration
        )
    }

    /// Builds a Network-framework certificate-mode manager with a specific certificate policy.
    private func makeCertificateModeManager(policy: PeerCertificatePolicy) throws -> PeerConnectionManager {
        let configuration = PeerSecurityConfiguration(
            encryptionPreference: .required,
            securityIdentity: nil,
            certificatePolicy: policy
        )
        return PeerConnectionManager(
            serviceType: "cert-\(UUID().uuidString.prefix(8).lowercased())",
            securityConfiguration: configuration,
            backend: .networkFramework,
            networkSecurity: .certificate(identity: try PeerNetworkCertificateFixtures.identity(.alice))
        )
    }

    /// Expects `.error(PeerConnectionError.certificatePolicyRequired)` from `manager`.
    private func expectPolicyRequiredError(from manager: PeerConnectionManager) -> XCTestExpectation {
        let reported = expectation(description: "certificatePolicyRequired emitted")
        manager.listenOn({ event in
            if case .error(let error) = event,
               case PeerConnectionError.certificatePolicyRequired? = error as? PeerConnectionError {
                reported.fulfill()
            }
        }, withKey: "policy-required")
        return reported
    }

    /// Builds a manager with a specific invitation policy.
    private func makeManager(invitationPolicy: PeerInvitationPolicy,
                             connectionType: PeerConnectionType = .automatic) -> PeerConnectionManager {
        return PeerConnectionManager(
            serviceType: "inv-\(UUID().uuidString.prefix(8).lowercased())",
            connectionType: connectionType,
            invitationPolicy: invitationPolicy
        )
    }

    /// Applies the manager certificate policy and returns the resulting handler value.
    private func evaluateCertificatePolicy(manager: PeerConnectionManager, certificate: [Any]?) -> Bool? {
        var result: Bool?
        manager.handleCertificate(peer: manager.peer, certificate: certificate) { accepted in
            result = accepted
        }
        return result
    }

    /// Applies the manager invitation policy and returns the resulting handler value.
    private func evaluateInvitationPolicy(manager: PeerConnectionManager, context: Data?) -> Bool? {
        var result: Bool?
        manager.handleInvitation(peer: manager.peer, context: context) { accepted in
            result = accepted
        }
        return result
    }
}
