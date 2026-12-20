require "json"

package = JSON.parse(File.read(File.join(__dir__, "package.json")))

Pod::Spec.new do |s|
  s.name         = "NitroVisionCameraAnvil"
  s.version      = package["version"]
  s.summary      = package["description"]
  s.homepage     = package["homepage"]
  s.license      = package["license"]
  s.authors      = package["author"]

  # The Swift code uses the async AVAsset loading API, which needs iOS 15.
  s.platforms    = { :ios => min_ios_version_supported }
  s.source       = { :git => "https://github.com/Gautham495/react-native-nitro-vision-camera-anvil.git", :tag => "#{s.version}" }

  s.source_files = [
    "ios/**/*.{swift}",
    "ios/**/*.{m,mm}",
    "cpp/**/*.{hpp,cpp}",
  ]

  s.frameworks = ["AVFoundation", "CoreMedia", "CryptoKit", "UIKit", "UniformTypeIdentifiers"]

  # Declares the disk-space API use (volumeAvailableCapacityForImportantUsage).
  s.resource_bundles = {
    "NitroVisionCameraAnvilPrivacy" => ["ios/PrivacyInfo.xcprivacy"],
  }

  load 'nitrogen/generated/ios/NitroVisionCameraAnvil+autolinking.rb'
  add_nitrogen_files(s)

  s.dependency 'React-jsi'
  s.dependency 'React-callinvoker'
  # For HybridCameraOutputSpec and NativeCameraOutput.
  s.dependency 'VisionCamera'

  install_modules_dependencies(s)
end
