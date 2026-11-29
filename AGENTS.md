voxy是一个Minecraft远视距模组。

但是voxy只支持高版本OpenGL，因此无法在macOS上运行。

与此同时Minecraft官方在26+版本添加了vulkan支持，这使得voxy在macOS下流畅运行成为可能。

---

你的任务是：将voxy移植到macOS，重写OpenGL后端为vulkan。

移植的目标版本：26.3, Minecraft的反编译后的源代码我放在了./MinecraftSrc/目录下，分别有26.3和26.2的源代码。

资源和普通光栅绘制使用 RenderPearl API

Voxy 的 compute 和 GPU-driven culling增加自己的后端接口。Vulkan 实现需要获得底层 Vulkan command buffer、buffer 和 pipeline 能力；不能只依赖 RenderPearl 的公开 API。

你不需要像原版一样硬依赖sodium。

---

运行测试世界的命令是

./gradlew runTestWorld

每次修改完都要用这个命令验证，运行20s无问题、无崩溃、无报错才算验证完毕。这个命令会自动进入 `voxy_test` 世界并按配置截图，截图保存在 `./run/screenshots`，里面的世界图片需要符合你的预期。当前运行的log永远在 `./run/logs/latest.log` 中查看。

支持通过 Gradle `-P` 或 `-D` 传入以下可选参数（均提供默认值）：
- `voxy.testWorld.mode`：运动模式，默认 `still`（静止不动）；可选 `rotate`（水平旋转 360°）、`ascend`（垂直上升），支持逗号组合（如 `rotate,ascend`）。
- `voxy.testWorld.view`：俯仰视角，默认 `keep`（保持存档上一次的视角）；可选 `up`（仰视 -30°）、`down`（俯视 +30°）、`level`（平视 0°），或直接指定俯仰角度数字。
- `voxy.testWorld.shots`：截图张数，默认 `8`（设为 `0` 则不截图）。
- `voxy.testWorld.duration`：预热后运行持续时间（秒），默认 `20`。

示例：`./gradlew runTestWorld -Pvoxy.testWorld.mode=rotate,ascend -Pvoxy.testWorld.view=down -Pvoxy.testWorld.shots=6 -Pvoxy.testWorld.duration=15`

---

需要注意的是，在 macOS/MoltenVK 上，不能完整复刻 Voxy 当前的 GPU 生成 count 后由 GPU 决定 draw 数的提交机制及其性能特性。但可以完整复刻算法和画面：GPU 仍生成 indirect commands，只是最终由 CPU 预先编码固定上限的普通 indirect draws，未使用命令的 instanceCount=0。这会有明显 CPU 编码开销，必须成为 macOS 的显式性能降级路径。

不要试图把 Voxy 直接建立在 26.3 的公开 RenderPearl API 上。它只提供 vertex/index/uniform/indirect buffer，UniformType 也只有 sampler、uniform buffer 和 texel buffer；没有 storage-buffer 用法、compute pipeline 或 dispatch API。GpuBuffer、UniformType。

因此应把 RenderPearl 当作资源/帧流程/原版 render target 的所有者，并实现一个受版本隔离的 VulkanBridge，通过 mixin accessor 访问 Minecraft 的 Vulkan command buffer、buffer、texture、pipeline 和同步点。所有 Mojang 私有类访问只放在这个 bridge 模块，不能散落到 LOD、world 或 meshing 逻辑里。

---

## 使用 mcpfabric 控制 `./gradlew runClient` 客户端

默认客户端已安装 `run/mods/mcpfabric-1.0.1+26.3.jar`（配置文件：`run/config/mcpfabric.config.json`）。当通过 `./gradlew runClient` 启动客户端时，`mcpfabric` 会在本地启动 HTTP JSON-RPC 桥接（默认 `127.0.0.1:25599`），并将当前实例的 `url`、`token` 等信息写入 `~/.mcpfabric/bridge.json`。

### 1. 接口调用格式
直接读取 `~/.mcpfabric/bridge.json` 中的 `url` 和 `token`，向 `POST <url>/rpc` 发送请求（无需额外启动 MCP server）：
- Headers：`Content-Type: application/json`、`Authorization: Bearer <token>`
- Body：`{"jsonrpc":"2.0","id":1,"method":"<method>","params":{...}}`
- 返回：`{"ok": true, "result": ...}` 或 `{"ok": false, "error": {"code": ..., "message": ...}}`

**注意**：HTTP `/rpc` 使用**点号命名**（如 `info.status`），而不是 MCP 文档里的下划线工具名（如 `get_status`）。完整可用方法列表可直接从 `info.status` 返回的 `result.methods` 中获取。

### 2. 常用操作流程
1. **启动与等待就绪**：后台启动 `./gradlew runClient`，等待端口 `25599` 监听（`lsof -i :25599`）并确认 `~/.mcpfabric/bridge.json` 已更新。
2. **检查状态与存档**：
   - `info.status`：查看当前 `side`、`capabilities` 与全部可用 `methods`。
   - `session.worlds`：列出单人/多人世界（测试存档为 `sp:voxy_test`）。
3. **进入世界**：
   - `session.join`：`{"worldId": "sp:voxy_test"}`（异步进图）。
   - 轮询 `screen.get`，直到 `result.inWorld == true`。注意 `voxy_test` 默认视角为垂直俯视（`pitch = 90.0`）。
4. **控制与观察**：
   - 读取玩家状态：`player.getState`（返回 `x`/`y`/`z`/`yaw`/`pitch`/`gameMode` 等）。
   - 旋转视角：`control.look`，支持绝对角度 `{"yaw": 0.0, "pitch": 15.0}` 或相对增量 `{"deltaYaw": 90.0, "deltaPitch": -10.0}`；也可用 `control.lookAt`（`{"x": ..., "y": ..., "z": ...}`）。
   - 移动与交互：`control.setInput`、`control.stop`、`control.jumpOnce`、`nav.pathTo` 等。
   - 截图与场景：`vision.screenshot` 返回 `result.width`、`result.height` 和 `result.base64`（PNG 图像，解码即可保存查看）；`vision.describeScene` 可获取射线/实体描述。
5. **清理**：验证结束后记得终止后台 `./gradlew runClient` 任务，避免残留进程。

### 3. 常用 RPC 方法速查
- **信息/会话**：`info.status`、`info.capabilities`、`session.worlds`、`session.join`、`session.info`、`screen.get`、`screen.close`
- **玩家/控制**：`player.getState`、`player.getInventory`、`control.look`、`control.lookAt`、`control.setInput`、`control.stop`、`control.jumpOnce`
- **视觉/感知**：`vision.screenshot`、`vision.describeScene`、`perception.blocks`、`perception.entities`、`perception.scan`
- **服务端/世界**（进单人世界集成服可用；若在主菜单则 `serverPresent: false`）：`world.getBlock`、`world.setBlock`、`world.raycast`、`command.run`、`players.teleport`
- **默认关闭的开关**（见 `run/config/mcpfabric.config.json`）：`enableUiControl`、`enableMenuUiControl`、`enableSupervisedControl`、`enableDevTools` 默认均为 `false`。

### 4. 实战经验与常见陷阱
- **启动前先查端口与存档锁**：在启动 `./gradlew runClient` 或 `./gradlew runTestWorld` 之前，先用 `lsof -i :25599` 和 `lsof run/saves/voxy_test/session.lock` 检查是否已有残留/运行中的客户端实例。如果已有实例占用 `voxy_test`，切勿直接再起第二个 `runClient`——新实例会顺延端口（如 `25600`）并覆盖 `~/.mcpfabric/bridge.json`（导致丢失旧实例的 `token`），同时新实例也无法进入被锁住的 `sp:voxy_test`（`joinable: false` / `not_joinable`）。应先确认是否清理旧实例后再启动。
- **确认进图与就绪状态**：启动后等待 `bridge.json` 更新并轮询 `screen.get`，直到 `canJoin == true` 或 `inWorld == true` 再执行 `session.join` 或世界操作。
- **传参与实体选择器注意事项**：
  - `command.run` 在集成服务端执行，`@s` 会报 `未找到实体`，应使用 `@p` 或具体玩家名（可通过 `players.list` 获取）。
  - `players.teleport` 必须传 `player` 参数，例如 `{"player": "<name>", "x": 112.4, "y": 151.0, "z": 246.25}`。
  - `world.getBlocks` 的范围参数为对象 `{"from": {"x":..,"y":..,"z":..}, "to": {"x":..,"y":..,"z":..}}`。
  - `world.setBlock` 的方块参数名是 `blockId`（如 `{"x": 112, "y": 149, "z": 246, "blockId": "minecraft:barrier"}`）。
- **高空悬停防坠落**：在创造模式下 `tp` 到高空后，如果玩家此前未处于飞行状态，等待渲染的几秒内会直接自由落体掉回地面。定点高空截图前应在脚下（如 `y - 2`）临时放置隐形方块 `minecraft:barrier`（通过 `command.run` 执行 `setblock` 或 `world.setBlock`），截图后再用 `player.getState` 复核 `y` 坐标并将屏障方块恢复为 `minecraft:air`。
- **渲染问题快速二分定位**：遇到画面破洞、黑块或 Z-fighting 时，先临时关闭 Voxy 渲染（`run/config/voxy-config.json` 中 `"enable_rendering": false`）用 `mcpfabric` 截一张纯原版对照图区分原版 vs Voxy，必要时在着色器中按 pass 染色，一帧即可定位归属，避免盲猜。
