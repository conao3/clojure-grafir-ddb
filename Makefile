GENERATED := src/grafir/ddb/generated

.PHONY: check check-fast check-generated check-lint check-clj audit generate format test-ddb test-native jar deploy

check-fast:
	nix fmt -- --ci
	lake -d lean build --wfail
	leankeel --output text source check-source --config lean/leankeel.toml --paths lean
	$(MAKE) check-generated
	$(MAKE) check-lint
	$(MAKE) check-clj

check: check-fast test-ddb

generate:
	lake -d lean build --wfail
	leanfran generate

check-generated:
	bash scripts/check-generated.sh

check-lint:
	clj-kondo --lint build.clj src test smoke
	cljstyle check build.clj src test smoke

check-clj:
	clojure -M:test --skip-meta :integration

test-ddb:
	bash scripts/run-ddb-tests.sh

test-native:
	bash scripts/run-native-smoke.sh

audit:
	lake -d audit build --wfail

format:
	nix fmt
	cljstyle fix build.clj src test smoke

jar:
	clojure -T:build jar

deploy:
	clojure -T:build deploy
