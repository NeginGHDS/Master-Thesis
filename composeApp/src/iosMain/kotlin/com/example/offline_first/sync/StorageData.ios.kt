package com.example.offline_first.sync

import com.example.offline_first.util.toNSData
import dev.gitlive.firebase.storage.Data

actual fun ByteArray.toStorageData(): Data = Data(toNSData())
