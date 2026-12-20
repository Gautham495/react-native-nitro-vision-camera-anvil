package com.margelo.nitro.nitrovisioncameraanvil

import com.facebook.react.BaseReactPackage
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.module.model.ReactModuleInfoProvider

/**
 * Lets the React Native CLI autolink this library. Loading this class loads the native
 * library, which registers the Nitro hybrid objects.
 */
class NitroVisionCameraAnvilPackage : BaseReactPackage() {
  override fun getModule(name: String, reactContext: ReactApplicationContext): NativeModule? = null

  override fun getReactModuleInfoProvider(): ReactModuleInfoProvider = ReactModuleInfoProvider { HashMap() }

  companion object {
    init {
      nitrovisioncameraanvilOnLoad.initializeNative()
    }
  }
}
