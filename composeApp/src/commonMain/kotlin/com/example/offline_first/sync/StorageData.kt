package com.example.offline_first.sync

import dev.gitlive.firebase.storage.Data

/** Wraps raw bytes in Firebase Storage's [Data] — its constructor differs per platform. */
expect fun ByteArray.toStorageData(): Data
