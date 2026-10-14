package com.margelo.nitro.nitrovisioncameraanvil
  
import com.facebook.proguard.annotations.DoNotStrip

@DoNotStrip
class NitroVisionCameraAnvil : HybridNitroVisionCameraAnvilSpec() {
  override fun multiply(a: Double, b: Double): Double {
    return a * b
  }
}
