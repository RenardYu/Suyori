import Foundation

private final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

func requestData(_ url: URL, key: String, body data: Data? = nil,
                 onFrame: ((Int, String) async throws -> Bool)? = nil) async throws -> Data {
    var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
    request.timeoutInterval = data == nil ? 15 : 45
    if let data {
        request.httpMethod = "POST"
        request.httpBody = data
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    }
    request.setValue("Bearer " + key, forHTTPHeaderField: "Authorization")
    let session = URLSession(configuration: .ephemeral, delegate: NoRedirect(), delegateQueue: nil)
    defer { session.invalidateAndCancel() }
    let (stream, response) = try await session.bytes(for: request)
    let status = (response as? HTTPURLResponse)?.statusCode ?? -1

    var body = Data()
    if status != 200 {
        // 限制错误体长度，保留状态码，不向任务库传递原始错误文本。
        do {
            for try await byte in stream {
                if body.count >= 16384 { break }
                body.append(byte)
            }
        } catch { throw ServiceError(status: status) }
        throw ServiceError(status: status, body: body)
    }
    if response.mimeType == "text/event-stream", let onFrame {
        try await readEvents(stream, onFrame: onFrame)
        return Data()
    }
    for try await byte in stream {
        guard body.count < 512 * 1024 else { throw URLError(.dataLengthExceedsMaximum) }
        body.append(byte)
    }
    guard !body.isEmpty else { throw URLError(.cannotParseResponse) }
    return body
}

// 仅按空行切分 SSE 帧，整帧解码，避免多字节字符被截断。
func readEvents<Bytes: AsyncSequence>(_ bytes: Bytes,
    onFrame: (Int, String) async throws -> Bool) async throws where Bytes.Element == UInt8 {
    var frame = Data()
    var seq = 0, total = 0
    var lineEmpty = true
    for try await byte in bytes {
        total += 1
        guard total <= 512 * 1024 else { throw URLError(.dataLengthExceedsMaximum) }
        if byte == 13 { continue }
        if byte == 10 && lineEmpty {
            try Task.checkCancellation()
            if frame.isEmpty { continue }
            seq += 1
            guard let text = String(data: frame, encoding: .utf8) else { throw URLError(.cannotParseResponse) }
            if try await onFrame(seq, text) { return }
            frame.removeAll(keepingCapacity: true)
        } else {
            frame.append(byte)
            lineEmpty = byte == 10
        }
    }
    throw URLError(.networkConnectionLost)
}
