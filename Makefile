.DEFAULT_GOAL := help

# Optional local settings. Keep values plain (no shell-style `export` or quotes).
-include .env

PYTHON ?= python3
NPM ?= npm
ADB ?= adb
ANDROID_DIR := android
ANDROID_APK := $(ANDROID_DIR)/app/build/outputs/apk/debug/app-debug.apk
ANDROID_PACKAGE ?= org.pixelstream
ANDROID_ACTIVITY ?= .MainActivity

.PHONY: help test check check-roku deploy android-build android-install android-connect android-device

help: ## Show available tasks
	@awk 'BEGIN {FS = ":.*##"} /^[a-zA-Z0-9_-]+:.*##/ {printf "  %-20s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

test: ## Run workstation Python tests
	$(PYTHON) -m unittest discover -s tests -v

check-roku: ## Check native BrightScript syntax
	$(NPM) run check:roku

check: test check-roku ## Run workstation tests and Roku syntax check

deploy: ## Package and deploy the Roku receiver (ROKU_DEV_TARGET required)
	@test -n "$(ROKU_DEV_TARGET)" || { echo "Set ROKU_DEV_TARGET in .env or the environment." >&2; exit 2; }
	ROKU_DEV_TARGET="$(ROKU_DEV_TARGET)" \
	ROKU_DEV_PASSWORD="$(ROKU_DEV_PASSWORD)" \
	PIXELSTREAM_FALLBACK_URL="$(PIXELSTREAM_FALLBACK_URL)" \
	tools/deploy_roku.sh

android-build: ## Build the Android debug APK and run unit tests
	cd $(ANDROID_DIR) && ./gradlew assembleDebug testDebugUnitTest

android-install: ## Install built APK to the selected ADB device
	$(ADB) install -r $(ANDROID_APK)

android-connect: ## Connect to an Android device over Wi-Fi (ANDROID_DEVICE=host:port)
	@test -n "$(ANDROID_DEVICE)" || { echo "Set ANDROID_DEVICE to the Wi-Fi ADB address, e.g. 192.168.1.42:5555." >&2; exit 2; }
	$(ADB) connect "$(ANDROID_DEVICE)"
	$(ADB) -s "$(ANDROID_DEVICE)" get-state

android-device: android-build ## Build, install, and launch on the Wi-Fi ADB device
	@test -n "$(ANDROID_DEVICE)" || { echo "Set ANDROID_DEVICE to the Wi-Fi ADB address, e.g. 192.168.1.42:5555." >&2; exit 2; }
	$(ADB) connect "$(ANDROID_DEVICE)"
	$(ADB) -s "$(ANDROID_DEVICE)" install -r $(ANDROID_APK)
	$(ADB) -s "$(ANDROID_DEVICE)" shell am start -n $(ANDROID_PACKAGE)/$(ANDROID_ACTIVITY)
