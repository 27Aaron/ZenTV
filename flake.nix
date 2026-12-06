{
  description = "Development environment for Yangshipin Android TV player";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-26.11";

  outputs =
    { nixpkgs, ... }:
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
          default = pkgs.mkShellNoCC {
            packages = [ pkgs.jdk21_headless ];
            env.JAVA_HOME = pkgs.jdk21_headless.home;

            shellHook = ''
              # Reuse the existing Android SDK (e.g. from Android Studio) instead of downloading one.
              sdk="''${ANDROID_HOME:-''${ANDROID_SDK_ROOT:-}}"
              if [ -z "$sdk" ]; then
                for candidate in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" "/opt/android-sdk"; do
                  if [ -x "$candidate/platform-tools/adb" ]; then
                    sdk="$candidate"
                    break
                  fi
                done
              fi

              if [ -n "$sdk" ]; then
                export ANDROID_HOME="$sdk"
                latest_bt="$(
                  find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d 2>/dev/null \
                    | sort -V | tail -n 1
                )"
                for dir in "$sdk/emulator" "$latest_bt" "$sdk/platform-tools"; do
                  if [ -n "$dir" ] && [ -d "$dir" ]; then
                    export PATH="$dir:$PATH"
                  fi
                done
              fi
            '';
          };

          # On-demand shell for generating launcher icons and banners (tools/icons/build.py).
          icons = pkgs.mkShellNoCC {
            packages = [
              (pkgs.python3.withPackages (ps: [
                ps.numpy
                ps.pillow
              ]))
            ];
          };
        }
      );
    };
}
