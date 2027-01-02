# truly_ui on the iPhone through CocoaPods, for a build with Swift Package
# Manager off (Package.swift is the same code).
Pod::Spec.new do |s|
  s.name             = 'truly_ui'
  s.version          = '0.1.0'
  s.summary          = 'The build number of each Truly app, shared between them.'
  s.homepage         = 'https://trulysuite.com'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Truly Suite' => 'trulysuite.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'truly_ui/Sources/truly_ui/**/*.swift'
  s.resource_bundles = { 'truly_ui_privacy' => ['truly_ui/Sources/truly_ui/PrivacyInfo.xcprivacy'] }
  s.dependency 'Flutter'
  s.platform         = :ios, '15.0'
  s.swift_version    = '5.0'
end
