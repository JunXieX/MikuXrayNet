package net.mikumc.mikuxraynet.cache;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

/**
 * 下载源准入：明文 http 的 jar 会在本进程里执行静态块（{@code Class.forName(..., true, loader)}），
 * 中间人换包等价于任意代码执行。只认 https（本机回环与 file 留给离线自测/自建镜像）。
 */
class ZstdDownloadSourceTest {

  @Test
  void httpsIsAccepted() {
    assertNotNull(ZstdSupport.repositoryRoot(null), "空值表示回落默认 https 地址");
    assertNotNull(ZstdSupport.repositoryRoot("  "));
    assertNotNull(ZstdSupport.repositoryRoot("https://repo1.maven.org/maven2"));
    assertNotNull(ZstdSupport.repositoryRoot("HTTPS://Mirror.Example.COM/repo"));
  }

  @Test
  void plainHttpIsRejected() {
    assertNull(ZstdSupport.repositoryRoot("http://mirror.example.com/repo"),
        "明文下载源可被替换成任意 jar 并在本进程执行，必须拒绝");
    assertNull(ZstdSupport.repositoryRoot("ftp://example.com/repo"));
  }

  @Test
  void repositoriesHaveAnAbsoluteDirectoryAndAnUnambiguousTransport() {
    assertNull(ZstdSupport.repositoryRoot("file:relative-mirror"));
    assertNull(ZstdSupport.repositoryRoot("file://remote.example.invalid/repository"));
    assertNull(ZstdSupport.repositoryRoot("https:///missing-host"));
    assertNull(ZstdSupport.repositoryRoot("[::1]"));
    assertNotNull(ZstdSupport.repositoryRoot("http://[::1]:8080/repository"));
  }

  @Test
  void loopbackAndFileAreAllowedForSelfHostedTesting() {
    assertNotNull(ZstdSupport.repositoryRoot("http://127.0.0.1:8080/repo"));
    assertNotNull(ZstdSupport.repositoryRoot("http://localhost:8080/repo"));
    assertNotNull(ZstdSupport.repositoryRoot("file:/srv/mirror"));
  }
}