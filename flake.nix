{
  description = "grafir-ddb: Inspectable DynamoDB adapter and AWS Lambda helper for grafir with a Lean 4 verified kernel";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";
    flake-parts.url = "github:hercules-ci/flake-parts";
    treefmt-nix = {
      url = "github:numtide/treefmt-nix";
      inputs.nixpkgs.follows = "nixpkgs";
    };
    leankeel = {
      url = "github:conao3/rust-leankeel";
      inputs.nixpkgs.follows = "nixpkgs";
      inputs.leanfran.follows = "leanfran";
    };
    leanfran = {
      url = "github:conao3/lean-leanfran";
      inputs.nixpkgs.follows = "nixpkgs";
    };
  };

  outputs =
    inputs:
    inputs.flake-parts.lib.mkFlake { inherit inputs; } {
      systems = [
        "x86_64-linux"
        "aarch64-linux"
        "aarch64-darwin"
      ];

      imports = [ inputs.treefmt-nix.flakeModule ];

      perSystem =
        {
          config,
          pkgs,
          system,
          ...
        }:
        let
          jdk = pkgs.jdk25;
          clojure = pkgs.clojure.override { inherit jdk; };
          # leanfran and leankeel publish no aarch64-linux package, so that system
          # runs, tests, and builds the library but does not regenerate or lint `lean/`.
          leanTools = builtins.filter (p: p != null) [
            (inputs.leanfran.packages.${system}.leanfran or null)
            (
              if inputs.leankeel.packages.${system} ? default then
                inputs.leankeel.packages.${system}.default.overrideAttrs { doCheck = false; }
              else
                null
            )
          ];
          motoEnv = pkgs.python3.withPackages (ps: [
            ps.moto
            ps.flask
            ps.flask-cors
            ps.werkzeug
          ]);
        in
        {
          devShells.default = pkgs.mkShell {
            inputsFrom = [
              config.treefmt.build.devShell
              config.devShells.native
            ];
            packages = [
              pkgs.clj-kondo
              pkgs.cljstyle
              pkgs.lean4
              pkgs.jq
            ]
            ++ leanTools;
            GRAALVM_HOME = "${pkgs.graalvmPackages.graalvm-ce}";
          };

          # The tools of `make test-native` and `make test-ddb` only.
          devShells.native = pkgs.mkShell {
            packages = [
              jdk
              clojure
              motoEnv
              pkgs.graalvmPackages.graalvm-ce
              pkgs.gnumake
              pkgs.curl
            ];
            GRAALVM_HOME = "${pkgs.graalvmPackages.graalvm-ce}";
          };

          treefmt = {
            projectRootFile = "flake.nix";
            programs.nixfmt.enable = true;
          };
        };
    };
}
