// swift-tools-version:5.9
import PackageDescription

let package = Package(
  name: "TalsecRuntime",
  platforms: [
    .iOS(.v15),
  ],
  products: [
    .library(name: "TalsecRuntime", targets: ["TalsecRuntime"]),
  ],
  targets: [
    .binaryTarget(
      name: "TalsecRuntime",
      url: "https://storage.googleapis.com/talsec-artifact-repository/freerasp/ios/react-native/9.0.3/TalsecRuntime.xcframework.zip",
      checksum: "a8da1bad877bf16c58c0f09ade2aa825b618aaebb9ac154843a2dbc17a50a946"
    ),
  ]
)
