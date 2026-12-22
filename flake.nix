{
  description = "grafir-ddb: Inspectable DynamoDB adapter and AWS Lambda helper for Grafir with a Lean 4 verified kernel";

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
          leanfran = inputs.leanfran.packages.${system}.leanfran;
          motoEnv = pkgs.python3.withPackages (ps: [
            ps.moto
            ps.flask
            ps.flask-cors
            ps.werkzeug
          ]);
        in
        {
          devShells.default = pkgs.mkShell {
            inputsFrom = [ config.treefmt.build.devShell ];
            packages = [
              jdk
              clojure
              pkgs.clj-kondo
              pkgs.cljstyle
              pkgs.lean4
              leanfran
              inputs.leankeel.packages.${system}.default
              motoEnv
              pkgs.graalvmPackages.graalvm-ce
              pkgs.gnumake
              pkgs.jq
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
