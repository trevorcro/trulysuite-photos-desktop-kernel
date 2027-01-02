# The Share Extension target (ShareLink) of every app that takes a shared link
# (Surf and Float Browser, 2026-12-29; A Truly Suite Launcher, 2026-12-31), added
# to its Xcode project on the Mac that builds it. The app keeps only
#   ios/extensions/add_targets.rb                calls add_share_extension
#   ios/extensions/ShareLink/Info.plist          its words and its scheme
#   ios/extensions/ShareLink/ShareLink.xcconfig  Flutter's version numbers
# and the Swift is ShareViewController.swift beside this file, for all.
# tools/apple/apple_build.yml runs add_targets.rb from the app's folder, before
# `flutter build ios --config-only`, in the runner's checkout only; it can be run
# any number of times.
#
# After Screen Capture's add_targets.rb, which explains each step. LOGGED
# DUPLICATION: Screen Capture, Spam Shield and Keyboard still hold their own
# copies of the target making (theirs have entitlements, this has none: no App
# Group). APPLICATION_EXTENSION_API_ONLY has to be YES: Xcode refuses the archive
# without it.
require 'xcodeproj'

SHARE_NAME = 'ShareLink'
SHARE_IOS = '16.0'

def share_file(group, path)
  group.files.find { |f| f.real_path.to_s == path } || group.new_reference(path)
end

# Signs [path]'s entitlements for the App Group too; made when there are none.
def share_group(path, group)
  key = 'com.apple.security.application-groups'
  held = File.exist?(path) ? Xcodeproj::Plist.read_from_path(path) : {}
  held[key] = ((held[key] || []) + [group]).uniq
  Xcodeproj::Plist.write_to_path(held, path)
end

# ios_dir: the app's ios folder. app_id: its bundle id. group: the App Group files
# are left in (Mail; Info.plist's TrulyShareGroup), which has to be registered at
# Apple and turned on for both App IDs, else the archive is refused; put into both
# targets' entitlements here, in the runner's checkout only.
def add_share_extension(ios_dir, app_id, group: nil)
  project = Xcodeproj::Project.open(File.join(ios_dir, 'Runner.xcodeproj'))
  runner = project.targets.find { |t| t.name == 'Runner' }
  abort 'add_share_extension.rb: no Runner target' unless runner

  # The files
  swift = File.join(__dir__, 'ShareViewController.swift')
  own = File.join(ios_dir, 'extensions', SHARE_NAME)
  [swift, File.join(own, 'Info.plist'), File.join(own, "#{SHARE_NAME}.xcconfig")].each do |f|
    abort "add_share_extension.rb: no #{f}" unless File.exist?(f)
  end
  extensions_group = project.main_group.children.find { |g| g.display_name == 'extensions' } ||
                     project.main_group.new_group('extensions', 'extensions')
  folder = extensions_group.children.find { |g| g.display_name == SHARE_NAME } ||
          extensions_group.new_group(SHARE_NAME, SHARE_NAME)
  swift_ref = share_file(folder, swift)
  share_file(folder, File.join(own, 'Info.plist'))
  xcconfig_ref = share_file(folder, File.join(own, "#{SHARE_NAME}.xcconfig"))

  # The target
  ext = project.targets.find { |t| t.name == SHARE_NAME } ||
        project.new_target(:app_extension, SHARE_NAME, :ios, SHARE_IOS, nil, :swift)
  unless ext.source_build_phase.files_references.include?(swift_ref)
    ext.add_file_references([swift_ref])
  end

  # Debug, Release and Profile, each from Release's settings when missing.
  configs = ext.build_configuration_list
  %w[Debug Release Profile].each do |name|
    next if configs[name]
    source = configs['Release'] || configs.build_configurations.first
    copy = project.new(Xcodeproj::Project::Object::XCBuildConfiguration)
    copy.name = name
    copy.build_settings = Marshal.load(Marshal.dump(source.build_settings))
    configs.build_configurations << copy
  end

  if group
    share_group(File.join(ios_dir, 'Runner', 'Runner.entitlements'), group)
    share_group(File.join(own, "#{SHARE_NAME}.entitlements"), group)
  end

  ext.build_configurations.each do |config|
    config.base_configuration_reference = xcconfig_ref
    s = config.build_settings
    s['PRODUCT_BUNDLE_IDENTIFIER'] = "#{app_id}.#{SHARE_NAME}"
    s['PRODUCT_NAME'] = '$(TARGET_NAME)'
    s['INFOPLIST_FILE'] = "extensions/#{SHARE_NAME}/Info.plist"
    s['GENERATE_INFOPLIST_FILE'] = 'NO'
    if group
      s['CODE_SIGN_ENTITLEMENTS'] = "extensions/#{SHARE_NAME}/#{SHARE_NAME}.entitlements"
    end
    s['CODE_SIGN_STYLE'] = 'Automatic'
    s['IPHONEOS_DEPLOYMENT_TARGET'] = SHARE_IOS
    s['SWIFT_VERSION'] = '5.0'
    s['TARGETED_DEVICE_FAMILY'] = '1,2'
    s['SDKROOT'] = 'iphoneos'
    s['SKIP_INSTALL'] = 'YES'
    s['APPLICATION_EXTENSION_API_ONLY'] = 'YES'
    s['ENABLE_BITCODE'] = 'NO'
    s['LD_RUNPATH_SEARCH_PATHS'] = ['$(inherited)', '@executable_path/Frameworks',
                                    '@executable_path/../../Frameworks']
    s['SWIFT_OPTIMIZATION_LEVEL'] = config.name == 'Debug' ? '-Onone' : '-O'
  end

  # Embedded in Runner, before Thin Binary, and built first.
  embed = runner.copy_files_build_phases.find { |p| p.name == 'Embed App Extensions' } ||
          runner.new_copy_files_build_phase('Embed App Extensions')
  embed.dst_subfolder_spec = '13' # PlugIns
  embed.dst_path = ''
  unless embed.files_references.include?(ext.product_reference)
    build_file = embed.add_file_reference(ext.product_reference, true)
    build_file.settings = { 'ATTRIBUTES' => ['RemoveHeadersOnCopy'] }
  end
  thin = runner.build_phases.index { |p| p.respond_to?(:name) && p.name == 'Thin Binary' }
  runner.build_phases.move(embed, thin) if thin && runner.build_phases.index(embed) > thin
  runner.add_dependency(ext) unless runner.dependencies.any? { |d| d.target == ext }

  project.save
  puts "add_share_extension.rb: #{app_id}.#{SHARE_NAME} is in Runner"
end
