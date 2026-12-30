/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.common

import java8.nio.channels.SeekableByteChannel
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import me.zhanghai.android.files.util.closeSafe
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonReadableChannelException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future

abstract class AbstractFileByteChannel(
    private val isAppend: Boolean,
    private val shouldCancelRead: Boolean = true,
    private val joinCancelledRead: Boolean = false
) : ForceableChannel, SeekableByteChannel {
    private var position = 0L
    private val readBuffer = ReadBuffer()
    private val ioLock = Any()

    @Volatile
    private var isOpen = true
    private val closeLock = Any()

    @Throws(IOException::class)
    final override fun read(destination: ByteBuffer): Int {
        ensureOpen()
        if (isAppend) {
            throw NonReadableChannelException()
        }
        val remaining = destination.remaining()
        if (remaining == 0) {
            return 0
        }
        return synchronized(ioLock) {
            readBuffer.read(destination).also {
                if (it != -1) {
                    position += it
                }
            }
        }
    }

    protected open fun onReadAsync(
        position: Long,
        size: Int,
        timeoutMillis: Long
    ): Future<ByteBuffer> =
        @OptIn(DelicateCoroutinesApi::class)
        GlobalScope.async(Dispatchers.IO) {
            withTimeout(timeoutMillis) {
                runInterruptible {
                    onRead(position, size)
                }
            }
        }
            .asFuture()

    @Throws(IOException::class)
    protected open fun onRead(position: Long, size: Int): ByteBuffer {
        throw NotImplementedError()
    }

    @Throws(IOException::class)
    final override fun write(source: ByteBuffer): Int {
        ensureOpen()
        val remaining = source.remaining()
        if (remaining == 0) {
            return 0
        }
        synchronized(ioLock) {
            try {
                if (isAppend) {
                    onAppend(source)
                    position = onSize()
                } else {
                    onWrite(position, source)
                    position += remaining - source.remaining()
                }
            } catch (e: IOException) {
                // The channel may have been closed concurrently (e.g. a cancelled job).
                // Fail as interrupted so that callers don't treat it as an I/O error.
                if (!isOpen) {
                    throw InterruptedIOException().apply { initCause(e) }
                }
                throw e
            }
            return remaining
        }
    }

    @Throws(IOException::class)
    protected abstract fun onWrite(position: Long, source: ByteBuffer)

    @Throws(IOException::class)
    protected open fun onAppend(source: ByteBuffer) {
        val position = onSize()
        onWrite(position, source)
    }

    @Throws(IOException::class)
    final override fun position(): Long {
        ensureOpen()
        synchronized(ioLock) {
            if (isAppend) {
                position = onSize()
            }
            return position
        }
    }

    final override fun position(newPosition: Long): SeekableByteChannel {
        ensureOpen()
        if (isAppend) {
            // Ignored.
            return this
        }
        synchronized(ioLock) {
            readBuffer.reposition(position, newPosition)
            position = newPosition
        }
        return this
    }

    @Throws(IOException::class)
    final override fun size(): Long {
        ensureOpen()
        return onSize()
    }

    @Throws(IOException::class)
    final override fun truncate(size: Long): SeekableByteChannel {
        ensureOpen()
        require(size >= 0)
        synchronized(ioLock) {
            val currentSize = onSize()
            if (size >= currentSize) {
                return this
            }
            onTruncate(size)
            position = position.coerceAtMost(size)
        }
        return this
    }

    @Throws(IOException::class)
    protected abstract fun onTruncate(size: Long)

    @Throws(IOException::class)
    protected abstract fun onSize(): Long

    @Throws(IOException::class)
    final override fun force(metaData: Boolean) {
        ensureOpen()
        synchronized(ioLock) {
            onForce(metaData)
        }
    }

    @Throws(IOException::class)
    protected open fun onForce(metaData: Boolean) {}

    private fun ensureOpen() {
        synchronized(closeLock) {
            if (!isOpen) {
                // Fail as interrupted so that operations on a closed (e.g. cancelled) channel
                // are treated as a cancel by callers rather than an I/O error dialog.
                throw InterruptedIOException().apply { initCause(ClosedChannelException()) }
            }
        }
    }

    final override fun isOpen(): Boolean = synchronized(closeLock) { isOpen }

    @Throws(IOException::class)
    final override fun close() {
        synchronized(closeLock) {
            if (!isOpen) {
                return
            }
            isOpen = false
        }
        // Abort the in-flight read so that close() doesn't block on it. Cancellable reads
        // (e.g. local, FTP) are cancelled directly and release ioLock promptly. Non-cancellable
        // reads (e.g. SMB) cannot be aborted without poisoning the connection, so the read
        // thread is left to observe the closed state and fail with InterruptedIOException.
        readBuffer.closeSafe()
        if (shouldCancelRead) {
            // Ensure onClose() doesn't race with an in-flight read on the underlying stream;
            // the cancelled read releases ioLock promptly, so this wait is fast.
            synchronized(ioLock) {
                onClose()
            }
        } else {
            // onClose() (e.g. SMB's closeNoWait) is expected to be safe concurrently.
            onClose()
        }
    }

    protected fun setClosed() {
        synchronized(closeLock) {
            isOpen = false
        }
    }

    @Throws(IOException::class)
    protected open fun onClose() {}

    private inner class ReadBuffer : Closeable {
        private val buffer = ByteBuffer.allocate(BUFFER_SIZE).apply { limit(0) }
        private var nextReadPosition = 0L
        private var readSize = BUFFER_SIZE

        private val pendingReads = ArrayDeque<Pair<Long, Future<ByteBuffer>>>()
        private val pendingReadLock = Any()
        @Volatile
        private var isClosed = false
        private var inflightRead: Future<ByteBuffer>? = null

        @Throws(IOException::class)
        fun read(destination: ByteBuffer): Int {
            if (!buffer.hasRemaining()) {
                readIntoBuffer()
                if (!buffer.hasRemaining()) {
                    return -1
                }
            }
            val length = destination.remaining().coerceAtMost(buffer.remaining())
            val bufferLimit = buffer.limit()
            buffer.limit(buffer.position() + length)
            destination.put(buffer)
            buffer.limit(bufferLimit)
            return length
        }

        @Throws(IOException::class)
        private fun readIntoBuffer() {
            val (position, future) = synchronized(pendingReadLock) {
                val pair = if (pendingReads.isEmpty()) {
                    readIntoBufferAsync()
                } else {
                    pendingReads.removeFirst()
                }
                inflightRead = pair.second
                pair
            }
            val newBuffer = try {
                future.get()
            } catch (e: CancellationException) {
                failPendingReads(position)
                throw InterruptedIOException().apply { initCause(e) }
            } catch (e: InterruptedException) {
                failPendingReads(position)
                throw InterruptedIOException().apply { initCause(e) }
            } catch (e: ExecutionException) {
                failPendingReads(position)
                val exception = e.cause ?: e
                if (isClosed) {
                    throw InterruptedIOException().apply { initCause(exception) }
                }
                if (exception is IOException) {
                    throw exception
                } else {
                    throw IOException(exception)
                }
            } finally {
                synchronized(pendingReadLock) {
                    inflightRead = null
                }
            }
            synchronized(pendingReadLock) {
                if (isClosed) {
                    throw InterruptedIOException().apply { initCause(ClosedChannelException()) }
                }
                buffer.clear()
                buffer.put(newBuffer)
                buffer.flip()
                if (!buffer.hasRemaining()) {
                    return
                }
                if (buffer.remaining() < readSize) {
                    // A short read makes the positions of the queued reads stale, so discard
                    // them and re-issue reads at the size the server actually returns. This
                    // avoids repeatedly discarding in-flight reads on servers with a smaller
                    // read cap (e.g. many SMB servers return 64KB-512KB per read).
                    cancelPendingReads()
                    nextReadPosition = position + buffer.remaining()
                    readSize = buffer.remaining()
                }
                while (pendingReads.size < MAX_PENDING_READS) {
                    pendingReads.addLast(readIntoBufferAsync())
                }
            }
        }

        private fun readIntoBufferAsync(): Pair<Long, Future<ByteBuffer>> {
            val position = nextReadPosition
            val future = onReadAsync(position, readSize, TIMEOUT_MILLIS)
            nextReadPosition += readSize
            return position to future
        }

        private fun failPendingReads(failedPosition: Long) {
            synchronized(pendingReadLock) {
                nextReadPosition = failedPosition
            }
            cancelPendingReads()
        }

        fun reposition(oldPosition: Long, newPosition: Long) {
            if (newPosition == oldPosition) {
                return
            }
            val newBufferPosition = buffer.position() + (newPosition - oldPosition)
            if (newBufferPosition in 0..buffer.limit()) {
                buffer.position(newBufferPosition.toInt())
            } else {
                cancelPendingReads()
                buffer.limit(0)
                nextReadPosition = newPosition
            }
        }

        override fun close() {
            synchronized(pendingReadLock) {
                isClosed = true
            }
            cancelPendingReads()
        }

        private fun cancelPendingReads() {
            synchronized(pendingReadLock) {
                while (pendingReads.isNotEmpty()) {
                    val (_, future) = pendingReads.removeFirst()
                    cancelRead(future)
                }
                inflightRead?.let { cancelRead(it) }
            }
        }

        private fun cancelRead(future: Future<ByteBuffer>) {
            if (!shouldCancelRead) {
                return
            }
            future.cancel(true)
            if (joinCancelledRead) {
                try {
                    future.get()
                } catch (e: Exception) {
                    // Ignored
                }
            }
        }
    }

    companion object {
        private const val BUFFER_SIZE = 1024 * 1024
        private const val TIMEOUT_MILLIS = 60_000L
        private const val MAX_PENDING_READS = 2
    }
}
