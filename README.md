# CpuLatencyTest

Android 上测 CPU 核间单向访问延迟（ns）的小工具：两个线程分别钉在两个核上做
ping-pong，测的是 store→load 的跨核环形延迟，除 2 得到单程。

## 构建

需要 **JDK 17+**（本机 PATH 上的 `java` 是 11，不够；Gradle 9 / AGP 8.11 都要求 17+）。

```powershell
$env:JAVA_HOME = 'C:\Program Files\Zulu\zulu-21'
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:testDebugUnitTest
```

`local.properties` 里的 `sdk.dir` 是机器相关的；换机器要自己生成一份（Android Studio 会自动写）。

### 发布签名

`release` 默认产出 unsigned 包。要签名就在仓库根目录放 `keystore.properties`：

```properties
storeFile=/absolute/path/to/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

文件存在时 `app/build.gradle.kts` 会自动挂上 signingConfig；不存在时不影响构建。

## 测量方法

- 每次 `measureOnePair(src, dst, samples)` 跑 5 个 pass，每个 pass 取 `samples/5` 个样本，
  一个样本是 500 次 ping-pong 往返的整体耗时（把 `clock_gettime` 的开销摊薄到 500 次里）。
- 每个 pass 取 1% 分位（p1），5 个 pass 取最好的一次，再 `/2/500` 得到单程 ns。
- 样本数的下限是 **500**，不是随便定的：p1 的索引是 `(samples/5)/100`，
  samples=100 时每 pass 只有 20 个样本、索引整除成 0，等于直接取最小值，
  一次调度抖动就能把结果带偏。500 是 1% 分位开始有意义的最小值。
  代价很小——8 核满跑 100 样本用 22s，500 样本用 24s，时间主要在固定开销上。
- 对角线是**同核 store→load 的下限**（同一个计时方式），用来判断跨核那部分里有多少是
  协议/硬件固有开销；它不参与 Avg/Min/Max 统计。
- 钉核用 `sched_setaffinity` + `sched_getcpu` 复核（厂商调度器会不断改写线程亲和性，
  设一次不算数）。返回 `N/A` 表示真的钉不上（EINVAL/EPERM，在 cpuset 外），
  `err` 表示钉上了但样本被迁核污染或超时。
- 测量会临时把调用线程钉到 `src` 核，退出时通过 `AffinityGuard` 还原原始掩码——
  JNI 调用落在协程工作线程上，那个线程之后还要继续用。

矩阵底色是相对着色：最慢的格子红、最快的绿，仅用于目视对比，不跨设备比较。

## 已知限制

- **必须在前台跑**。进程进入后台会被 cgroup freezer 冻住，单个样本的墙钟时间会拉长上百倍，
  结果看起来"正常"但已经不可信；所以 `ON_STOP` 会直接中止当前测量。
- 厂商调度器（os_cpu_vip_sched / xring / cgroup task profile）可能把线程弹走或拒绝钉核，
  这时会出现成片的 `N/A` 或 `err`，是设备策略问题，不是测量代码的问题。
- `MASK_UNKNOWN = -1` 与"64 个核全部可用"的掩码理论上冲突；Android SoC 远没到这个规模。
- 模糊顶栏需要 API 33+（RuntimeShader）。24–32 会自动退化成不透明顶栏，
  但 `miuix-blur` 的类仍然在包里，低版本没有实机验证过。
- 矩阵结果只存在内存里（旋转/深浅色切换不会丢，因为 Activity 自己吃掉 configChanges）。
  进程被杀就没了，跑完先 Copy Data to Clipboard。

## 目录

```
app/src/main/java/com/example/cpulatency/
    MainActivity.kt      UI + 测量调度
    LatencyFormat.kt     纯函数（掩码格式化），有 JVM 单测
app/src/main/cpp/
    cpu_latency.cpp      ping-pong 测量、钉核、协作式取消
app/src/test/            JVM 单测
artifacts/               历史截图 / logcat / uiautomator dump（不参与构建）
```

## 下载

签名 APK 在 [Releases](https://github.com/Blackstone234/AndroidCpuLatencyTest/releases) 页面。
Gitee 镜像：[gitee.com/blackstone234/android-cpu-latency-test](https://gitee.com/blackstone234/android-cpu-latency-test)。

## 许可

Apache License 2.0，全文见 [LICENSE](LICENSE)。

```
Copyright 2026 Blackstone234

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

