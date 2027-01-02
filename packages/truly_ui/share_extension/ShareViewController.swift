// One of our apps in the iPhone's Share sheet, for every app that takes a link
// (Surf and Float Browser, 2026-12-29; A Truly Suite Launcher, 2026-12-31). It
// shows nothing of its own: what was shared opens the app at
// <scheme>://share?text=<the link or words>, or ?name=<a file's name>, where
// OwnLinks hears it. No App Group: that fits in the address.
//
// With TrulyShareGroup (Mail, 2026-12-31) the files themselves are taken: all of
// it is left in that App Group's shared_in/<time>/ (share.json, and each file in
// a numbered folder), where truly_share_receive finds it, and the app is opened
// at <scheme>://share. Not opened, it waits there.
//
// Each app's extensions/ShareLink/Info.plist says:
//   TrulyShareScheme   the app's scheme (CFBundleURLTypes in its own)
//   TrulyShareRefused  what to tell the person when iOS does not open the app
//   TrulyShareCopies   true: the link is copied then
//   TrulyShareFiles    true: a file is taken, by its name alone
//   TrulyShareGroup    the App Group (add_share_extension's group: signs for it)
//
// iOS gives a Share Extension no promised way to open its app. It is asked
// through the responder chain, as receive_sharing_intent does for Truly One.
import UIKit
import UniformTypeIdentifiers

final class ShareViewController: UIViewController {
  private var started = false

  private func setting(_ key: String) -> Any? {
    Bundle.main.object(forInfoDictionaryKey: key)
  }

  override func viewDidAppear(_ animated: Bool) {
    super.viewDidAppear(animated)
    guard !started else { return }
    started = true
    Task { @MainActor in
      if let group = self.setting("TrulyShareGroup") as? String {
        await self.leave(in: group)
      } else if let text = await self.sharedText() {
        self.openApp(with: URLQueryItem(name: "text", value: text))
      } else if self.setting("TrulyShareFiles") as? Bool == true,
        let name = await self.fileName()
      {
        self.openApp(with: URLQueryItem(name: "name", value: name))
      } else {
        self.say("There is no link in what was shared.")
      }
    }
  }

  private var items: [NSExtensionItem] {
    extensionContext?.inputItems.compactMap { $0 as? NSExtensionItem } ?? []
  }

  private var providers: [NSItemProvider] { items.flatMap { $0.attachments ?? [] } }

  /// The link shared, else the words (YouTube shares either).
  @MainActor
  private func sharedText() async -> String? {
    for provider in providers
    where provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
      let item = try? await provider.loadItem(forTypeIdentifier: UTType.url.identifier)
      if let url = item as? URL, !url.isFileURL { return url.absoluteString }
    }
    for provider in providers
    where provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) {
      let item = try? await provider.loadItem(forTypeIdentifier: UTType.plainText.identifier)
      if let words = item as? String, !words.isEmpty { return words }
    }
    return items.compactMap { $0.attributedContentText?.string }.first { !$0.isEmpty }
  }

  /// Everything shared, left in the App Group for the app.
  @MainActor
  private func leave(in group: String) async {
    let disk = FileManager.default
    guard let shared = disk.containerURL(forSecurityApplicationGroupIdentifier: group) else {
      say("The app could not be reached.")
      return
    }
    let name = String(Int(Date().timeIntervalSince1970 * 1000))
    let inbox = shared.appendingPathComponent("shared_in", isDirectory: true)
    let part = inbox.appendingPathComponent(name + ".part", isDirectory: true)
    do {
      try disk.createDirectory(at: part, withIntermediateDirectories: true)
      var words: [String] = []
      var files: [[String: String]] = []
      var leftOut = 0
      for provider in providers {
        if let text = await linkOrWords(provider) {
          if !words.contains(text) { words.append(text) }
          continue
        }
        let folder = part.appendingPathComponent(String(files.count), isDirectory: true)
        try disk.createDirectory(at: folder, withIntermediateDirectories: true)
        if let file = await copyFile(provider, into: folder) {
          files.append(file)
        } else {
          leftOut += 1
        }
      }
      let said = items.compactMap { $0.attributedContentText?.string }.first { !$0.isEmpty }
      if words.isEmpty, let said { words.append(said) }
      let share: [String: Any] = [
        "text": words.joined(separator: "\n"), "files": files, "leftOut": leftOut,
      ]
      try JSONSerialization.data(withJSONObject: share)
        .write(to: part.appendingPathComponent("share.json"))
      // Whole only now.
      try disk.moveItem(at: part, to: inbox.appendingPathComponent(name, isDirectory: true))
    } catch {
      try? disk.removeItem(at: part)
      say("It could not be shared: \(error.localizedDescription)")
      return
    }
    openApp(with: nil)
  }

  /// A link, or words that are not a file.
  @MainActor
  private func linkOrWords(_ provider: NSItemProvider) async -> String? {
    if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) { return nil }
    for type in [UTType.url.identifier, UTType.plainText.identifier]
    where provider.hasItemConformingToTypeIdentifier(type) {
      let item = try? await provider.loadItem(forTypeIdentifier: type)
      if let url = item as? URL { return url.isFileURL ? nil : url.absoluteString }
      if let words = item as? String, !words.isEmpty { return words }
    }
    return nil
  }

  /// Copied on the disk, never read into memory: an extension is given little.
  @MainActor
  private func copyFile(_ provider: NSItemProvider, into folder: URL) async -> [String: String]? {
    let types = provider.registeredTypeIdentifiers
    guard
      let type = types.first(where: {
        $0 != UTType.fileURL.identifier && UTType($0)?.conforms(to: .data) == true
      }) ?? types.first
    else { return nil }
    let suggested = provider.suggestedName
    return await withCheckedContinuation { done in
      _ = provider.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
        guard let url else {
          done.resume(returning: nil)
          return
        }
        var name = url.lastPathComponent
        if let suggested, !suggested.isEmpty {
          let ending = url.pathExtension
          name =
            ending.isEmpty || suggested.lowercased().hasSuffix("." + ending.lowercased())
            ? suggested : suggested + "." + ending
        }
        name = name.replacingOccurrences(of: "/", with: "_")
        do {
          // Gone when this returns, so copied here.
          try FileManager.default.copyItem(at: url, to: folder.appendingPathComponent(name))
          let mime = UTType(type)?.preferredMIMEType ?? "application/octet-stream"
          done.resume(returning: ["name": name, "mime": mime])
        } catch {
          done.resume(returning: nil)
        }
      }
    }
  }

  /// A shared file's name; the file itself is not read.
  @MainActor
  private func fileName() async -> String? {
    for provider in providers
    where provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
      let item = try? await provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier)
      if let url = item as? URL { return url.lastPathComponent }
    }
    return providers.compactMap { $0.suggestedName }.first { !$0.isEmpty }
  }

  @MainActor
  private func openApp(with item: URLQueryItem?) {
    var link = URLComponents()
    link.scheme = setting("TrulyShareScheme") as? String
    link.host = "share"
    link.queryItems = item.map { [$0] }
    // URLComponents leaves "+" as it is, which Dart reads as a space.
    link.percentEncodedQuery = link.percentEncodedQuery?
      .replacingOccurrences(of: "+", with: "%2B")
    var responder: UIResponder? = self
    while let now = responder {
      if let application = now as? UIApplication, let url = link.url {
        application.open(url, options: [:]) { opened in
          if opened { self.finish() } else { self.refused(item?.value) }
        }
        return
      }
      responder = now.next
    }
    refused(item?.value)
  }

  @MainActor
  private func refused(_ text: String?) {
    if setting("TrulyShareCopies") as? Bool == true { UIPasteboard.general.string = text }
    say(setting("TrulyShareRefused") as? String ?? "The app could not be opened.")
  }

  @MainActor
  private func say(_ words: String) {
    let alert = UIAlertController(
      title: setting("CFBundleDisplayName") as? String, message: words, preferredStyle: .alert)
    alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in self.finish() })
    present(alert, animated: true)
  }

  private func finish() {
    extensionContext?.completeRequest(returningItems: nil)
  }
}
