# Voxy Forged Sabled

Voxy Forged Sabled 是面向 **Minecraft 1.21.1 / NeoForge** 的 Voxy 分支。它为 Sable 物理结构和附在上面的 Create 装配体生成 Voxy LOD。结构离开 Sable 的渲染或追踪范围后，Voxy 可以继续绘制最后一份快照。

## 1.1.6 更新

- 优化大型机械附近的 Sable 渲染。近景遮挡信息会参与区段剔除，绘制时也会更早跳过不属于当前批次的面。
- 附近的结构快照全部位于视野外时，跳过额外的近景深度处理。
- 使用 Iris 时，将 Sable 额外深度回写限制在可见结构的投影范围内。相机穿过结构包围盒等情况下保留完整视口，避免裁掉机体。

## 1.1.5 更新

- 修复高空垂直俯视升降时，超出 Sodium 绘制范围的海面可能闪黑或消失的问题。低空偶发的轻微闪烁仍在观察。
- 改善 Sable 结构与螺旋桨、舵面等附件的远近景交接。可选择周期检查，或在结构停止跟踪时采集并异步写入。
- 修复伪装楼梯面错位、轴承端面缺失和部分 Create 方块的连接纹理问题。改进模型去重、存档恢复、导入和后台任务退出处理。

## 兼容性

| 组件 | 要求 |
| --- | --- |
| Minecraft | 1.21.1 |
| Java | 21 |
| NeoForge | 21.1.219 或更高的 1.21.1 版本；实测实例使用 21.1.265 |
| Sodium | NeoForge 版 0.8 或更高兼容版本 |
| Forgified Fabric API | 对应 1.21.1 的 NeoForge 版本 |
| Sable | 可选；物理结构 LOD 使用 Sable 2.0.6 验证 |
| Create、Copycats+、Aeronautics、Iris | 按需要安装；无需全部安装 |

## 安装与升级

1. 退出游戏，备份现有的 Voxy JAR。
2. 将运行用的 `voxy-1.1.6.jar` 放进实例的 `mods`，同一个实例只保留一个 Voxy JAR。
3. 进世界后靠近要记录的飞机，等 Sable 同步船体及移动部件，再飞远观察交接。

从旧版升级时，已冻结的历史快照会继续使用当时保存的几何。靠近结构后执行 `/voxy sable rebake`，再离开 Sable 的渲染范围，即可用新的体素分配替换旧快照。

## 远景支持

船体和 Create 移动装配体烘焙时，每个源方块最多占一个世界格。格子冲突时会尝试相邻位置，以减少倾斜机翼的加厚和缺口。

- **Sable 船体和物理子结构**在模拟距离与客户端渲染距离之间也可以交给 Voxy。普通地形保留其近景遮挡规则，遮挡船体的真实方块仍会遮住船体 LOD。
- **Create 移动装配体**通过共同的装配实体接口读取方块。机械轴承、起重机、滑轮等部件可在客户端收到装配实体并能定位到所属 Sable 结构时生成快照。
- **Aeronautics 螺旋桨**保留实际桨叶方块，在静态 LOD 中对齐到最近的方块朝向。其他装配体通常保留抓拍时的角度，并按体素网格近似。
- **Create 流体管道**根据开口方向烘焙连接件。Create、Copycats+ 和 Simulated Copycats 的伪装方块用原始模型和保存的材质烘焙。

LOD 快照是静态的。极远处会简化薄片和小型部件；流体动画、实体附件和依赖实时渲染器的特效可能没有对应的 LOD。Iris 视距内接管需要能访问当前场景的深度纹理。 启用光影升频时，视距内接管使用光影实际绘制的深度区域。Sable 结构的 LOD 遇到缺失的天空光数据时，会使用露天快照的近似值。

## 配置和命令

配置文件位于实例的 `config/voxy-config.json`。

| 配置项 | 默认值 | 用途 |
| --- | --- | --- |
| `sable_compat` | `true` | 启用 Sable 快照捕获和交接 |
| `sable_ghost_persist` | `true` | 将快照保存在当前世界 Voxy 数据目录的 `sable/` 子目录 |
| `sable_periodic_refresh` | `true` | 定期检查结构变化以准备交接。设为 `false` 后，在 Sable 停止跟踪时采集，异步写入后更新远景。交接可能稍晚 |
| `sable_bake_interval_ticks` | `20` | 周期检查的间隔，正常速度下 20 tick 约为 1 秒 |
| `iris_full_state_capture` | `false` | 仅当 Iris 下 LOD 绘制报错后画面异常时建议启用。每次光影 LOD 绘制前额外保存 OpenGL 状态，供异常退出时恢复 |
| `sable_ghost_hull` | `false` | 启用可选的纯色外壳补位 |
| `sable_server_range_blocks` | `0` | 保持 Sable 原来的同步距离；正值仅影响集成服务器，会增加结构加载开销 |
| `sable_ghost_prune_ticks` | `0` | 禁用基于客户端缺失状态的自动清理 |

- `/voxy sable status` 查看桥接和快照状态。
- `/voxy sable rebake` 请求重抓当前加载的结构。
- `/voxy sable save` 立即保存待写入的快照。
- `/voxy sable clear` 清掉当前世界的远景快照。
- `/voxy sable on` 和 `/voxy sable off` 控制捕获。要撤掉已经写入的快照，请先执行 `clear`。

快照记录的是客户端曾收到的数据。想记录一艘从未同步过的船，需要先进入它的 Sable 同步范围。

## 从源码构建

使用 Java 21 和仓库里的 Gradle Wrapper。

```powershell
.\gradlew.bat build
```

Linux 或 macOS 使用 `./gradlew build`。产物位于 `build/libs/voxy-1.1.6.jar`。Sable API 参考 JAR 用于编译；运行时由玩家自己的模组实例提供。

反馈渲染问题时，请附上 Minecraft、NeoForge、Sable、Create 和 Iris 版本、模拟距离、渲染距离以及相关日志。若启用光影，请注明光影包名称。

## 致谢与许可

本项目基于 MCRcortex 的 Voxy 和 falling-colud 的 Voxy Forged 移植。Voxy 的原始许可见 [LICENSE.md](LICENSE.md)；Sable、Create 及其他兼容模组的代码和资产遵循各自的许可。
