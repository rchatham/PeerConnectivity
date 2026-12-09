//
//  PeerWireVectorTests.swift
//  PeerConnectivity
//
//  Created by Reid Chatham on 12/9/26.
//  Copyright © 2026 Reid Chatham. All rights reserved.
//

import XCTest
@testable import PeerConnectivity

/// Checks the Network backend against interop/vectors.json, which the Android library's
/// tests also check, so neither side can drift from the shared wire format alone.
final class PeerWireVectorTests: XCTestCase {

    private final class StubConnection : NetworkPeerConnectionCancellable {
        func cancel() {}
    }

    private lazy var vectors : [String:Any] = {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("interop/vectors.json")
        let data = try! Data(contentsOf: url)
        return try! JSONSerialization.jsonObject(with: data) as! [String:Any]
    }()

    private func object(_ key: String) -> [String:Any] { vectors[key] as! [String:Any] }
    private func array(_ key: String) -> [[String:Any]] { vectors[key] as! [[String:Any]] }

    private func bytes(hex: String) -> Data {
        var data = Data()
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            data.append(UInt8(hex[index..<next], radix: 16)!)
            index = next
        }
        return data
    }

    func testFramesEncodeAndDecodeToGoldenBytes() throws {
        var stream = Data()
        for vector in array("frames") {
            let kind = PeerNetworkFrameKind(rawValue: UInt8(vector["kind"] as! Int))!
            let frame = PeerNetworkFrame(kind: kind, payload: bytes(hex: vector["payloadHex"] as! String))
            XCTAssertEqual(frame.encoded(), bytes(hex: vector["encodedHex"] as! String))
            stream.append(frame.encoded())
        }
        var decoder = PeerNetworkFrameDecoder()
        var decoded : [PeerNetworkFrame] = []
        for byte in stream { decoded += try decoder.append(Data([byte])) }
        XCTAssertEqual(decoded.map { Int($0.kind.rawValue) }, array("frames").map { $0["kind"] as! Int })
    }

    func testInvalidHeadersAreRejected() {
        for header in vectors["invalidFrameHeadersHex"] as! [String] {
            var decoder = PeerNetworkFrameDecoder()
            XCTAssertThrowsError(try decoder.append(bytes(hex: header)))
        }
    }

    func testHandshakeDecodes() throws {
        let vector = object("handshake")
        let handshake = try JSONDecoder().decode(PeerNetworkHandshake.self, from: Data((vector["json"] as! String).utf8))
        XCTAssertEqual(handshake.protocolVersion, PeerNetworkHandshake.currentProtocolVersion)
        XCTAssertEqual(handshake.identity, PeerIdentity(identifier: vector["identifier"] as! String,
            displayName: vector["displayName"] as! String))

        for json in vectors["rejectedHandshakes"] as! [String] {
            let decoded = try? JSONDecoder().decode(PeerNetworkHandshake.self, from: Data(json.utf8))
            XCTAssertNotEqual(decoded?.protocolVersion, PeerNetworkHandshake.currentProtocolVersion)
        }
    }

    func testInvitationsDecode() throws {
        let vector = object("invitation")
        let invitation = try JSONDecoder().decode(PeerNetworkInvitation.self, from: Data((vector["json"] as! String).utf8))
        XCTAssertEqual(invitation.context, Data(base64Encoded: vector["contextBase64"] as! String))
        XCTAssertEqual(invitation.timeout, vector["timeout"] as! Double)

        let bare = object("invitationWithoutContext")
        let decoded = try JSONDecoder().decode(PeerNetworkInvitation.self, from: Data((bare["json"] as! String).utf8))
        XCTAssertNil(decoded.context)
        XCTAssertEqual(decoded.timeout, bare["timeout"] as! Double)
    }

    func testMessageEnvelopeMatchesTheSendMessageFormat() throws {
        let vector = object("messageEnvelope")
        let envelope = try JSONDecoder().decode([String:Data].self, from: Data((vector["json"] as! String).utf8))
        XCTAssertEqual(envelope["type"], Data((vector["type"] as! String).utf8))
        XCTAssertEqual(envelope["payload"], Data((vector["payloadJson"] as! String).utf8))
    }

    func testBonjourTypesAndTXTRecords() {
        for vector in array("bonjourTypes") {
            XCTAssertEqual(PeerNetworkBonjourService(serviceType: vector["serviceType"] as! String).bonjourType,
                vector["bonjourType"] as! String)
        }
        for vector in array("txtRecords") {
            let info = PeerNetworkDiscoveryInfo(txtRecordDictionary: vector["txt"] as! [String:String])
            guard vector["valid"] as! Bool else {
                XCTAssertNil(info)
                continue
            }
            XCTAssertEqual(info?.identity.identifier, vector["identifier"] as? String)
            XCTAssertEqual(info?.identity.displayName, vector["displayName"] as? String)
            XCTAssertEqual(info?.appInfo, vector["appInfo"] as? [String:String])
        }
    }

    func testTieBreakKeepsTheSameConnectionAsAndroid() {
        for vector in array("tieBreak") {
            let local = PeerIdentity(identifier: vector["local"] as! String, displayName: "L")
            let remote = PeerIdentity(identifier: vector["remote"] as! String, displayName: "R")
            let expected : NetworkPeerConnectionDirection = vector["keep"] as! String == "outbound" ? .outbound : .inbound
            XCTAssertEqual(NetworkPeerConnectionRegistry<StubConnection>.defaultDuplicateResolver(local: local,
                remote: remote, existing: .inbound, incoming: .outbound), expected)
            XCTAssertEqual(NetworkPeerConnectionRegistry<StubConnection>.defaultDuplicateResolver(local: local,
                remote: remote, existing: .outbound, incoming: .inbound), expected)
        }
    }
}
