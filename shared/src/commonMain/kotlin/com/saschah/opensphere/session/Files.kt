package com.saschah.opensphere.session

import okio.FileSystem
import okio.Path

fun Path.exists(): Boolean = FileSystem.SYSTEM.exists(this)
