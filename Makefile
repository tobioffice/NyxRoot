# SPDX-License-Identifier: Apache-2.0
.PHONY: build deploy clean

build:
	scripts/build.sh

deploy:
	scripts/deploy.sh

clean:
	rm -rf build
