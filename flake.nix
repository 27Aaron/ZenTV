{
  description = "央视频电视（Android TV 直播）的开发环境";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-26.11";

  outputs =
    { self, nixpkgs }:
    let
      systems = [
        "aarch64-darwin"
        "aarch64-linux"
        "x86_64-linux"
      ];
      forAllSystems = nixpkgs.lib.genAttrs systems;
    in
    {
      devShells = forAllSystems (
        system:
        let
          pkgs = nixpkgs.legacyPackages.${system};
        in
        {
          default = pkgs.mkShell {
            packages = [
              # 跑 Gradle 的 JDK。Android Studio 自带一份，这里是为了不开 Studio 也能在命令行构建
              pkgs.jdk21

              # 重新生成图标和横幅（tools/icons/build.py）要用的
              (pkgs.python3.withPackages (ps: [
                ps.numpy
                ps.pillow
              ]))
            ];

            shellHook = ''
              # Android SDK 不重复下载，跟 Android Studio 共用同一份：
              # 已经设了 ANDROID_HOME 就用它，否则按常见安装位置找。
              # Gradle 认 local.properties 里的 sdk.dir，其次才是 ANDROID_HOME，两者指向同一个目录。
              if [ -z "''${ANDROID_HOME:-}" ] && [ -z "''${ANDROID_SDK_ROOT:-}" ]; then
                for candidate in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" "/opt/android-sdk"; do
                  if [ -x "$candidate/platform-tools/adb" ]; then
                    export ANDROID_HOME="$candidate"
                    break
                  fi
                done
              fi
              if [ -n "''${ANDROID_HOME:-}" ]; then
                export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
              fi
            '';
          };
        }
      );
    };
}
