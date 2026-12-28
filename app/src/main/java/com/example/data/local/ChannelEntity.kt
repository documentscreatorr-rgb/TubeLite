package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "subscribed_channels")
data class ChannelEntity(
    @PrimaryKey
    val channelKey: String,
    val channelName: String,
    val channelUrl: String,
    val avatarUrl: String = "",
    val subscribedAt: Long = System.currentTimeMillis()
)
