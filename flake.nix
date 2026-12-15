{
  description = "ИИМодели — Kotlin Model Core, Android Shared Provider and SDK";
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/3457b69ac4aba6d9ea9a743370af160fb502db29";
  outputs = { self, nixpkgs }: let
    system = "x86_64-linux";
    pkgs = import nixpkgs { inherit system; };
  in {
    devShells.${system}.default = pkgs.mkShellNoCC {
      packages = with pkgs; [ python3 jdk21_headless android-tools just git clang llvmPackages.lld openssl ];
      LD_LIBRARY_PATH = pkgs.lib.makeLibraryPath [ pkgs.zlib pkgs.stdenv.cc.cc.lib ];
      shellHook = ''
        export GRADLE_USER_HOME="$PWD/.local/gradle"
        echo "ИИМодели: just check; just gradle-check; ./gradlew build lint. Android SDK input is explicit: ORG_GRADLE_PROJECT_androidJar."
      '';
    };
  };
}
