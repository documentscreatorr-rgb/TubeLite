package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ChannelDao {

    @Query("SELECT * FROM subscribed_channels ORDER BY subscribedAt DESC")
    fun observeAll(): Flow<List<ChannelEntity>>

    @Query("SELECT * FROM subscribed_channels WHERE channelKey = :channelKey LIMIT 1")
    suspend fun getByKey(channelKey: String): ChannelEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(channel: ChannelEntity)

    @Query("DELETE FROM subscribed_channels WHERE channelKey = :channelKey")
    suspend fun deleteByKey(channelKey: String)

    @Query("DELETE FROM subscribed_channels")
    suspend fun deleteAll()
}
