package com.margelo.nitro.nitrovisioncameraanvil

/** Error thrown by this library. `code` matches `RecorderErrorCode` in TypeScript. */
class VisionCameraAnvilException(
  val code: RecorderErrorCode,
  val detail: String,
  cause: Throwable? = null,
) : Exception("[${code.name.lowercase()}] $detail", cause)
