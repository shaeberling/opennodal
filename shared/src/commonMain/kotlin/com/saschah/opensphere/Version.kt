package com.saschah.opensphere

/** The version and the commit this build was made from, e.g. "0.1.3 (da2b32b)"; written into captures and panoramas. */
val APP_VERSION: String = if (BUILD_COMMIT.isEmpty()) VERSION_NAME else "$VERSION_NAME ($BUILD_COMMIT)"
