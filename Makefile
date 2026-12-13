.PHONY: verify verify-api verify-board

verify: verify-board verify-api

verify-board:
	node --test scripts/progress.test.mjs
	node scripts/progress.mjs

verify-api:
	mvn -f apps/api/pom.xml clean verify
