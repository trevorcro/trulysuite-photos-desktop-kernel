#
# truly_panorama's iPhone side through CocoaPods, for a build with Swift
# Package Manager off (truly_panorama/Package.swift is the same code).
# CoreMotion's device motion for panoramas (2026-12-16).
#
Pod::Spec.new do |s|
  s.name             = 'truly_panorama'
  s.version          = '0.1.0'
  s.summary          = "The iPhone's rotation for Truly Suite panoramas and photo spheres."
  s.homepage         = 'https://trulysuite.com'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Truly Suite' => 'trulysuite.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'truly_panorama/Sources/truly_panorama/**/*.swift'
  s.dependency 'Flutter'
  s.platform         = :ios, '13.0'
  s.frameworks       = 'CoreMotion'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.swift_version    = '5.0'
end
