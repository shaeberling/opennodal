package com.saschah.opennodal.session

import okio.FileSystem
import okio.Path

fun Path.exists(): Boolean = FileSystem.SYSTEM.exists(this)
