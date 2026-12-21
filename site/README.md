# MWYD download site

Source of https://mwyd.vercel.app. Vercel builds it from this folder on every push to `main`
(`build.sh`): it copies the APKs of the release for the version in `app/build.gradle` onto the
site, waiting for CI to publish that release if needed. Nothing to change here for a new release.
