#
# truly_permissions' iPhone side through CocoaPods, for a build with Swift
# Package Manager off (truly_permissions/Package.swift is the same code).
# Checks and asks for camera, microphone, photos, contacts, location and
# notifications (2026-12-21: a refused camera left the Camera spinning).
#
Pod::Spec.new do |s|
  s.name             = 'truly_permissions'
  s.version          = '0.1.0'
  s.summary          = "What a Truly app is allowed on the iPhone, and asking for it."
  s.homepage         = 'https://trulysuite.com'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Truly Suite' => 'trulysuite.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'truly_permissions/Sources/truly_permissions/**/*.swift'
  s.dependency 'Flutter'
  s.platform         = :ios, '13.0'
  s.frameworks       = 'AVFoundation', 'Photos', 'Contacts', 'CoreLocation', 'UserNotifications'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.swift_version    = '5.0'
end
