# Export Multichannel Figure for Fiji

Export the selected Z plane or rectangular ROI as a labeled multichannel PNG with a matching metadata TXT. Optional maximum projections, additive merge, custom layouts and portable display presets are supported.

## 安装 / Installation

1. Install [Fiji](https://fiji.sc/) with Bio-Formats and Groovy support.
2. Download [Export_Multichannel_Figure.groovy](https://github.com/HarrySuen626/fiji-export-multichannel-figure/releases/latest/download/Export_Multichannel_Figure.groovy) and copy it into the Fiji installation under `scripts/Plugins/`.
3. Restart Fiji, open a calibrated hyperstack, search for **Export Multichannel Figure** and click **Run**. Select a Z plane and click **Export current view**.

下载上面的 Groovy 文件，放入 Fiji 安装目录下的 `scripts/Plugins/`，重启 Fiji。升级时替换同名脚本。导出的 TXT 包含源路径和原始元数据，分享前请检查隐私信息。

## 出图

1. 在 Fiji 用 **Plugins → Bio-Formats → Bio-Formats Importer** 打开 ND2，使用 **Hyperstack** 和 **Composite**。多视野 ND2 在导入时选所需的 series。已打开多个视野时，点击要出图的那个图像窗口。 [Bio-Formats 导入说明](https://imagej.net/formats/bio-formats)
2. 拖动图像窗口底部的 Z 滑块。用矩形工具框选局部视野，或者清空选区以导出整幅。缩放窗口和拖动显示位置只影响屏幕预览。
3. 在 Fiji 主窗口右下角的 **Click here to search** 输入 `Export Multichannel Figure`，选中结果后点 **Run**。也可以从 **Plugins → Export Multichannel Figure** 打开。面板可以开着，切换视野、修改矩形或调好 Z 后，点 **Export current view**。勾选 **Include MIP** 时，左列是各通道共同选中的 Z 层，右列是同一视野和时间点的全栈最大强度投影。取消 **Include MIP** 时，图页只排当前 Z 层。两种模式都用各通道当前的 Fiji 显示范围和 LUT，**Include merge** 单独控制合并图。
4. 各通道标题下方会直接印出 **Display Min、Max、LUT** 和色带。有矩形裁剪时，图页顶部还会显示 ROI 左上角坐标和尺寸，坐标从 0 开始。若在 Fiji 手动做了扣背景或去噪，可以在 **Processing notes** 填写操作和参数，例如 `Rolling ball 50 px`。填写后会印在图页顶部，同时写入 TXT。成功导出后备注框自动清空。

## 导出视频

在原始 Hyperstack 上选好 ROI、Z 和 T。点 **Export video…**，选择 Z（固定当前 T）或 T（固定当前 Z），输入起止序号（从 1 开始，包含首尾，至少两帧）、播放 FPS（1–120，默认 5）和单通道或 Merge。Merge 使用 **Merge channels…** 的选择。只有一个可播放维度时只列出该维度。

点 OK 后在 Save to 目录生成带序号的 MJPEG AVI。每帧使用当前 LUT 和显示范围，标注 Z、T、通道和比例尺。无标定时 Scale bar 填 0，显示 Uncalibrated。画面长边最多 1600 px（不计标注），不做 MIP 或多格排版。播放 FPS 与采集时间间隔相互独立。视频有损压缩，仅用于展示。

每帧顶部显示视频编号、源文件名、原图尺寸、可读取的 Series 和成像参数，裁剪时标出 ROI。完整路径仅写入 TXT。每帧下方显示参与视频的各通道色带、Display Min、Max、LUT 和手填的 Processing notes。导出视频后备注保留，换图时请核对。插件不自动追踪扣背景或滤波历史。AVI 旁的同名 TXT 另记源路径、Z/T 范围、帧率、ROI、缩放尺寸、比例尺、位深和自定义 LUT 的 RGB 表。

## 选择多组叠加通道

点击 **Merge channels…**，每行勾选一组通道。点 **Add merge** 增加组合，例如第一行 C1+C2，第二行 C2+C3，第三行 C1+C2+C3。每行至少勾选一个通道，组合不能重复。**All** 全选本行，**Remove** 删除本行，**Reset to all channels** 恢复为一组全部通道。点 **OK** 保存并开启 **Include merge**。

**Export current view** 在同一张 PNG 保留全部单通道图和每组加色叠加结果。开启 MIP 后每组也生成投影。图注和 TXT 按顺序记录组合。**Layout…** 可分别移动每一组。视频在 **Video channels** 每次选一组或一个单通道。组合按通道总数保存在本机，显示预设 JSON 不含组合。换图时请核对通道顺序。

## 自定义排版

- 选中目标图，在出图面板点击 **Layout…**。设置 **Columns**，用 **Move earlier** 或 **Move later** 调整左侧列表顺序，右侧预览会同步显示。**Insert blank** 在选中位置前插入空位。点 **Use layout** 保存，再照常导出。
- 例如，4 通道图加合并图时，取消 **Include MIP**，设置 3 列并在 C4 前插入一个空位。第一排就是 C1、C2、C3，第二排是空位、C4、Merge。文件名和成像参数位于整张图页顶部。
- 同样的通道数、启用的合并组数及 MIP、Merge 选项会复用该排版。要恢复默认，点击 **Layout… → Default → Use layout**。

## 在不同视野复用显示设置

1. 选中参考图，在 Fiji 调好各通道的 Min/Max 和 LUT，点 **Save display preset**。面板会显示参考图名称。再次保存会更新这套预设，正常退出 Fiji 后下次启动仍可读取。
2. 点击另一张图像窗口，再点 **Apply display preset**。位深一致且通道数相同时，直接按 C1、C2 等编号套用，请确认两图通道顺序相同。
3. 预览效果并选好 Z 层和 ROI，再手动点 **Export current view**。PNG 会标注导出时实际使用的显示参数。扣背景、去噪等操作及其备注仍按该图实际步骤记录。

当目标图通道数较少时，**Apply display preset** 会打开 **Match Preset Channels**。为每个目标通道选择一个不同的预设通道。例如，给 4 通道图套用 8 通道预设，可以选择 C1←C2、C2←C4、C3←C6、C4←C8。选择确认后，若想在其他同构图像上一键复用，可以从当前图另存一份 4 通道预设。

### 保存为可携带的预设文件

- 点击 **Export preset…**，把面板当前显示的预设存成 `*.display-preset.json`。文件记录各通道的 Min/Max、完整 LUT、参考图标题及像素位深。不同批次可以各自保存一份。
- 下次打开 Fiji 或在另一台装有这个工具的电脑上使用时，先点 **Import preset…** 选中这份 JSON。导入后它会成为面板的当前预设。选中目标图，再点 **Apply display preset**。

## 编号、比例尺和保存位置

- **ID prefix** 留空时，编号按「来源前缀－视野－出图序号」递增。文件名已有视野号时直接沿用，例如 A1-2.nd2 → A1-2-1.png，A4-2(note).nd2 → A4-2-1.png。此类文件的第二及后续 Series 额外添加 -S2 等标记。旧式多视野文件按 Series 编号，比如 A3 的第 1 个视野第一次导出为 `A3-1-1`，再次导出为 `A3-1-2`。也可以填写自定义前缀，如 `A3-1`。
- **Scale bar** 填 `0` 自动选长度，或手动填写 µm。比例尺使用源图的 X 像素尺寸，并按导出后的图块尺寸换算。没有物理像素标定时，需用带标定的原始栈或先在 Fiji 设置已知比例。
- **Save to** 默认指向用户主目录下的 `Fiji-Figures`，可用 **Browse…** 更改。PNG 和同名 TXT 直接平铺保存到选定目录。已有同前缀的 PNG、TXT 和旧版编号子目录都参与续号。PNG 标注源文件、视野、Z 层和可取得的成像参数。TXT 还记录源路径、ROI、自定义 LUT 的 RGB 表及 Fiji 读取到的原始元数据。图组用于查看和汇报，定量分析使用原始栈。

