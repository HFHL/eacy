.PHONY: verify verify-api verify-board verify-gateway

verify: verify-board verify-gateway verify-api

verify-board:
	node --test scripts/progress.test.mjs
	node scripts/progress.mjs

verify-api:
	mvn -f apps/api/pom.xml clean verify

verify-gateway:
	@if [ ! -d node_modules ]; then npm ci --ignore-scripts --no-audit --no-fund; fi
	npm run test:gateway
