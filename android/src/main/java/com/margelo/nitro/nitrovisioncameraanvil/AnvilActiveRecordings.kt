package com.margelo.nitro.nitrovisioncameraanvil

import java.io.File

/**
 * Folders that belong to a live recorder in this process. Recovery, deletion and a second
 * recorder must stay away from them.
 */
internal object AnvilActiveRecordings {
  private val folders = HashSet<String>()

  /** Returns false when the folder is already claimed. */
  fun claim(folder: File): Boolean = synchronized(folders) { folders.add(folder.absoluteFile.normalize().path) }

  fun release(folder: File) {
    synchronized(folders) { folders.remove(folder.absoluteFile.normalize().path) }
  }

  fun contains(folder: File): Boolean = synchronized(folders) { folders.contains(folder.absoluteFile.normalize().path) }
}
