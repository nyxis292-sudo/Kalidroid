package com.kalidroid.app

object KaliPty {
    init {
        System.loadLibrary("kalipty")
    }

    external fun startProcess(
        cmd: String,
        args: Array<String>,
        envVars: Array<String>,
        cwd: String,
        cols: Int,
        rows: Int
    ): IntArray?

    external fun setWindowSize(masterFd: Int, cols: Int, rows: Int)

    external fun readFd(masterFd: Int, buf: ByteArray): Int

    external fun writeFd(masterFd: Int, data: ByteArray, length: Int): Int

    external fun waitFor(pid: Int): Int

    external fun closeSession(pid: Int, masterFd: Int)
}
