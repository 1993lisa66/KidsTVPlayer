package com.kidstv.player.data.source

/**
 * 按配置挑一个实现。
 *
 * 整个应用只有这一处 `when`，新增协议（SMB、NFS、S3…）只需要在这里加一个分支，
 * 扫描器、播放页、目录浏览器都不用动。
 */
object SourceFactory {

    fun create(config: SourceConfig): StorageSource = when (config.kind) {
        SourceKind.ALIST -> AlistSource(config)
        SourceKind.WEBDAV -> WebDavSource(config)
    }
}
