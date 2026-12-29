import groovy.transform.CompileStatic
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.xml.XmlSlurper
import ij.CompositeImage
import ij.IJ
import ij.ImagePlus
import ij.Prefs
import ij.WindowManager
import ij.gui.Roi
import ij.plugin.LutLoader
import ij.plugin.frame.ContrastAdjuster
import ij.process.ImageProcessor
import ij.process.LUT

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Window
import java.awt.image.BufferedImage
import java.awt.image.IndexColorModel
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.text.BreakIterator
import javax.imageio.ImageIO
import javax.swing.*
import javax.swing.filechooser.FileNameExtensionFilter

class FigureSource {
    static final List<String> BUILT_IN_LUTS = ['Grays', 'Red', 'Green', 'Blue', 'Cyan', 'Magenta', 'Yellow',
        'Fire', 'Ice', 'Spectrum', '3-3-2 RGB', 'Red/Green']

    static Map snapshot(ImagePlus image) {
        if (image == null) throw new IllegalArgumentException('Open or select an image stack in Fiji.')
        if (image.bitDepth == 24) {
            throw new IllegalArgumentException('Open the original grayscale channels as a composite hyperstack.')
        }
        def roi = image.roi
        if (roi != null && (roi.type != Roi.RECTANGLE || roi.getRoundRectArcSize() > 0)) {
            throw new IllegalArgumentException('Select a rectangular ROI, or clear the selection for the full image.')
        }
        def full = new Rectangle(0, 0, image.width, image.height)
        Rectangle area = roi == null ? full : full.intersection(roi.bounds)
        if (area.@width < 1 || area.@height < 1) throw new IllegalArgumentException('The selected ROI is empty.')

        def info = image.originalFileInfo
        String filename = info?.fileName ?: image.title
        def seriesProperty = image.getProperty('Series')
        def titleSeries = image.title =~ /(?i)\(series\s+(\d+)\)/
        Integer series = seriesProperty?.toString()?.isInteger() ? seriesProperty.toString().toInteger() + 1 :
            (titleSeries.find() ? titleSeries.group(1).toInteger() : null)
        String stem = filename.replaceFirst(/\.[^.]+$/, '')
        def field = stem =~ /^([A-Za-z]+\d+[-_]\d+)(?=$|[\s(（_-])/
        def sample = stem =~ /^([A-Za-z]+\d+)(?=[-_]|$)/
        String prefix = (sample.find() ? sample.group(1) : stem).replaceAll(/[^\p{L}\p{N}_-]+/, '_').take(75)

        def cal = image.calibration
        [
            image: image, stack: image.getStack(), title: image.title, file: filename,
            sourcePath: info?.directory ? new File(info.directory, filename).path : filename,
            series: series, prefix: field.find() ?
                field.group(1).replace('_', '-') + (series && series > 1 ? "-S$series" : '') :
                "${prefix ?: 'Image'}-${series ?: 1}".toString(),
            area: area, z: image.z, nz: image.nSlices, t: image.t, nt: image.nFrames,
            width: image.width, height: image.height, bitDepth: image.bitDepth,
            xUm: microns(cal.pixelWidth, cal.getXUnit()), yUm: microns(cal.pixelHeight, cal.getYUnit()),
            xml: info?.description, info: image.getInfoProperty(), channels: channelDisplay(image)
        ]
    }

    static List<Map> channelDisplay(ImagePlus image) {
        (1..image.nChannels).collect { int channel ->
            LUT lut = image instanceof CompositeImage ? image.getChannelLut(channel) : image.getProcessor().getLut()
            double low = channel == image.c || !(image instanceof CompositeImage) ? image.displayRangeMin : lut.min
            double high = channel == image.c || !(image instanceof CompositeImage) ? image.displayRangeMax : lut.max
            int[] colors = (0..255).collect { int i -> lut == null ? i * 0x010101 : lut.getRGB(i) & 0xFFFFFF } as int[]
            [low: low, high: high, colors: colors]
        }
    }

    static Double microns(double size, String unit) {
        def factors = ['nm': 0.001d, 'µm': 1d, 'um': 1d, 'micron': 1d, 'microns': 1d,
                       'micrometer': 1d, 'µmeter': 1d, 'mm': 1000d, 'cm': 10000d,
                       'm': 1000000d, 'inch': 25400d]
        Double factor = factors[unit?.toLowerCase(Locale.ROOT)?.replace('μ', 'µ')]
        factor != null && Double.isFinite(size) && size > 0 ? size * factor : null
    }

    static String number(double value) {
        String.format(Locale.ROOT, '%.5g', value).replaceFirst(/(\.\d*?[1-9])0+(?=e|$)/, '$1')
            .replaceFirst(/\.0+(?=e|$)/, '')
    }

    static List<String> lutNames(List channels) {
        def candidates = (BUILT_IN_LUTS + (IJ.getLuts() as List)).unique()
        def palettes = candidates.collectEntries { String name -> [(name): LutLoader.getLut(name)] }
        channels.collect { channel ->
            int[] colors = channel.colors as int[]
            def direct = palettes.find { _, palette -> matchesLut(palette, colors, false) }
            if (direct) return direct.key
            def inverted = palettes.find { _, palette -> matchesLut(palette, colors, true) }
            inverted ? "${inverted.key} (inverted)".toString() : 'Custom'
        }
    }

    static boolean matchesLut(IndexColorModel palette, int[] colors, boolean inverted) {
        if (palette == null || palette.getMapSize() != colors.length) return false
        for (int i = 0; i < colors.length; i++) {
            if ((palette.getRGB(inverted ? colors.length - 1 - i : i) & 0xFFFFFF) != colors[i]) return false
        }
        true
    }

    static Map acquisition(Map source) {
        def settings = [summary: [], channels: source.channels.withIndex().collect { _, i -> ["C${i + 1}".toString()] },
                        usedOme: false]
        if (!source.xml?.contains('<OME')) return settings
        def ome
        try {
            ome = new XmlSlurper(false, false).parseText(source.xml)
        } catch (Exception ex) {
            IJ.log("Figure export could not parse OME metadata: ${ex.message}")
            return settings
        }
        def entry = source.series == null ? (ome.Image.size() == 1 ? ome.Image[0] : null) :
            ome.Image.find { it.@ID.text() == "Image:${source.series - 1}" } ?:
            (source.series <= ome.Image.size() ? ome.Image[source.series - 1] : null)
        if (entry == null || entry.Pixels.size() != 1) return settings
        settings.usedOme = true
        def pixels = entry.Pixels
        source.xUm = source.xUm ?: xmlLength(pixels.@PhysicalSizeX.text(), pixels.@PhysicalSizeXUnit.text())
        source.yUm = source.yUm ?: xmlLength(pixels.@PhysicalSizeY.text(), pixels.@PhysicalSizeYUnit.text())
        def objectiveId = entry.ObjectiveSettings.@ID.text()
        def objective = ome.Instrument.find { it.@ID.text() == entry.InstrumentRef.@ID.text() }
            ?.Objective?.find { objectiveId && it.@ID.text() == objectiveId }
        if (objective?.size()) {
            def model = objective.@Model.text()
            def magnification = objective.@CalibratedMagnification.text() ?: objective.@NominalMagnification.text()
            def na = objective.@LensNA.text()
            if (model || magnification) {
                settings.summary << (model ?: "${number(magnification.toDouble())}× objective")
            }
            if (na) settings.summary << "NA ${number(na.toDouble())}"
        }
        def zStep = xmlLength(pixels.@PhysicalSizeZ.text(), pixels.@PhysicalSizeZUnit.text())
        if (source.nz > 1 && zStep != null) settings.summary << "ΔZ ${number(zStep)} µm"
        def bits = pixels.@SignificantBits.text()
        if (bits) settings.summary << "${bits}-bit acquisition"

        if (pixels.Channel.size() != source.channels.size()) return settings
        def planes = pixels.Plane.findAll { it.@TheT.text() == (source.t - 1).toString() }
        pixels.Channel.eachWithIndex { channel, int i ->
            def name = channel.@Name.text()
            if (name) settings.channels[i] << name
            def exposure = planes.findAll { it.@TheC.text() == i.toString() }.collect { plane ->
                String time = plane.@ExposureTime.text()
                String unit = plane.@ExposureTimeUnit.text() ?: 's'
                def factors = ['s': 1000d, 'ms': 1d, 'µs': 0.001d, 'μs': 0.001d, 'ns': 0.000001d]
                time.isDouble() && factors.containsKey(unit) ? time.toDouble() * factors[unit] : null
            }.findAll { it != null }.unique().sort()
            if (exposure) {
                String time = exposure.size() == 1 ? number(exposure[0]) :
                    "${number(exposure.first())}–${number(exposure.last())}"
                settings.channels[i] << "${time} ms"
            }
            def gain = channel.DetectorSettings.@Gain.text()
            if (gain) settings.channels[i] << "gain ${number(gain.toDouble())}"
            def excitation = xmlLength(channel.@ExcitationWavelength.text(), channel.@ExcitationWavelengthUnit.text(), 'nm')
            if (excitation != null) settings.channels[i] << "ex ${number(excitation * 1000)} nm"
        }
        settings
    }

    static Double xmlLength(String value, String unit, String fallback = 'µm') {
        value.isDouble() ? microns(value.toDouble(), unit ?: fallback) : null
    }
}

class DisplayPreset {
    static final String KEY = 'multichannel.figure.displayPreset'
    static final String SUFFIX = '.display-preset.json'
    private static final String FILE_FORMAT = 'fiji-multichannel-display-preset'
    private static final int FILE_VERSION = 1

    static Map save(ImagePlus image) {
        requireImage(image)
        def preset = [title: image.title, bitDepth: image.bitDepth, channels: FigureSource.channelDisplay(image)]
        remember(decode(JsonOutput.toJson(preset)))
    }

    private static Map remember(Map preset) {
        Prefs.set(KEY, JsonOutput.toJson(preset))
        preset
    }

    static Map load() {
        String value = Prefs.get(KEY, '')
        if (!value) return null
        try {
            return decode(value)
        } catch (Exception ex) {
            IJ.log('The saved figure display preset could not be loaded. Save a new preset.')
            return null
        }
    }

    static Path exportFile(Path destination, Map preset) {
        if (!preset) throw new IllegalArgumentException('Save or import a display preset first.')
        Path path = destination.toAbsolutePath().normalize()
        def contents = [format: FILE_FORMAT, version: FILE_VERSION] + preset
        String json = JsonOutput.prettyPrint(JsonOutput.toJson(contents)) + '\n'
        Path temporary = Files.createTempFile(path.parent, '.fiji-display-preset-', '.tmp')
        try {
            Files.write(temporary, json.getBytes(StandardCharsets.UTF_8))
            return Files.move(temporary, path)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    static Map importFile(Path path) {
        String json = new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        if (json.startsWith('\uFEFF')) json = json.substring(1)
        remember(decode(json, true))
    }

    static String suggestedFilename(String title) {
        String base = title.replaceFirst(/\.[A-Za-z0-9]+$/, '').replaceAll(/[^\p{L}\p{N}_-]+/, '_').take(72)
        ((base && !(base ==~ /(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])/)) ? base : 'Fiji') + SUFFIX
    }

    static Map decode(String value, boolean fromFile = false) {
        def preset
        try {
            preset = new JsonSlurper().parseText(value)
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException('The display preset is not valid JSON.', ex)
        }
        if (fromFile && (!(preset instanceof Map) || preset.format != FILE_FORMAT)) {
            throw new IllegalArgumentException('Choose a JSON file exported by Export preset.')
        }
        if (fromFile && preset.version != FILE_VERSION) {
            throw new IllegalArgumentException("Unsupported display preset file version ${preset.version}.")
        }
        if (!(preset instanceof Map) || !(preset.title instanceof String) ||
            !(preset.bitDepth in [8, 16, 32]) || !(preset.channels instanceof List) || !preset.channels) {
            throw new IllegalArgumentException('Invalid display preset.')
        }
        for (def channel : preset.channels) {
            if (!(channel instanceof Map) || !(channel.low instanceof Number) || !(channel.high instanceof Number) ||
                !Double.isFinite(channel.low.doubleValue()) || !Double.isFinite(channel.high.doubleValue()) ||
                channel.low > channel.high || !(channel.colors instanceof List) || channel.colors.size() != 256 ||
                !channel.colors.every { it instanceof Integer && it >= 0 && it <= 0xFFFFFF }) {
                throw new IllegalArgumentException('Invalid channel settings in the display preset.')
            }
        }
        [title: preset.title, bitDepth: preset.bitDepth,
         channels: preset.channels.collect { [low: it.low, high: it.high, colors: it.colors] }]
    }

    static void requireCompatibleImage(ImagePlus image, Map preset) {
        requireImage(image)
        if (preset == null) throw new IllegalArgumentException('Save or import a display preset first.')
        if (image.nChannels > preset.channels.size() || image.bitDepth != preset.bitDepth) {
            throw new IllegalArgumentException(
                "The preset uses ${preset.channels.size()} channels at ${preset.bitDepth}-bit. " +
                "This image has ${image.nChannels} channels at ${image.bitDepth}-bit.")
        }
    }

    static void apply(ImagePlus image, Map preset, List<Integer> channelMap = null) {
        requireCompatibleImage(image, preset)
        int targetChannels = image.nChannels
        int presetChannels = preset.channels.size()
        if (channelMap == null) {
            if (targetChannels != presetChannels) {
                throw new IllegalArgumentException('Choose a preset channel for each target channel.')
            }
            channelMap = (0..<targetChannels).toList()
        }
        if (channelMap.size() != targetChannels || channelMap.toSet().size() != targetChannels ||
            channelMap.any { it == null || it < 0 || it >= presetChannels }) {
            throw new IllegalArgumentException('Choose a different preset channel for each target channel.')
        }
        LUT[] tables = channelMap.collect { int index -> makeLut(preset.channels[index]) } as LUT[]
        if (!image.lockSilently()) throw new IllegalArgumentException('This image is busy. Retry when Fiji finishes.')
        try {
            LUT current = tables[image.c - 1]
            if (image instanceof CompositeImage) {
                image.setLuts(tables)
            } else {
                image.setLut(current)
            }
            image.setDisplayRange(current.min, current.max)
            image.updateAndDraw()
            if (image.getWindow() != null) ContrastAdjuster.update()
        } finally {
            image.unlock()
        }
    }

    static LUT makeLut(Map channel) {
        byte[] red = new byte[256]
        byte[] green = new byte[256]
        byte[] blue = new byte[256]
        int[] colors = channel.colors as int[]
        for (int i = 0; i < colors.length; i++) {
            red[i] = (byte) (colors[i] >>> 16)
            green[i] = (byte) (colors[i] >>> 8)
            blue[i] = (byte) colors[i]
        }
        def lut = new LUT(red, green, blue)
        lut.min = channel.low as double
        lut.max = channel.high as double
        lut
    }

    static void requireImage(ImagePlus image) {
        if (image == null) throw new IllegalArgumentException('Open or select an image in Fiji.')
        if (image.bitDepth == 24 || (image.nChannels > 1 && !(image instanceof CompositeImage))) {
            throw new IllegalArgumentException('Use a grayscale image or open the channels as a composite hyperstack.')
        }
    }
}

@CompileStatic
class FigurePixels {
    static void sample(ImageProcessor processor, Rectangle roi, float[] selected, float[] maximum) {
        int pixelsWide = processor.getWidth()
        int index = 0
        for (int y = roi.@y; y < roi.@y + roi.@height; y++) {
            int offset = y * pixelsWide + roi.@x
            for (int x = 0; x < roi.@width; x++, index++) {
                float value = processor.getf(offset + x)
                if (selected != null) selected[index] = value
                if (maximum != null && value > maximum[index]) maximum[index] = value
            }
        }
    }

    static BufferedImage color(float[] values, int w, int h, int[] lut, double low, double high) {
        int[] colors = new int[values.length]
        for (int i = 0; i < values.length; i++) {
            float value = values[i]
            int level = 0
            if (!Float.isNaN(value) && value > low) {
                level = value >= high ? 255 : (int) Math.round((value - low) * 255d / (high - low))
            }
            colors[i] = lut[level]
        }
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, w, h, colors, 0, w)
        return image
    }

    static void add(int[] target, int[] source) {
        for (int i = 0; i < target.length; i++) {
            int a = target[i]
            int b = source[i]
            int r = Math.min(255, ((a >>> 16) & 255) + ((b >>> 16) & 255))
            int g = Math.min(255, ((a >>> 8) & 255) + ((b >>> 8) & 255))
            int blue = Math.min(255, (a & 255) + (b & 255))
            target[i] = (r << 16) | (g << 8) | blue
        }
    }
}

class FigureLayout {
    static List<String> panelNames(int channels, boolean merge, boolean mip, List sets = null) {
        def groups = (1..channels).collect { "C${it}".toString() }
        if (merge && channels > 1) groups.addAll(sets ? MergeChoice.names(sets, channels) : ['Merge'])
        groups.collectMany { String group -> mip ? ["${group} · Z".toString(), "${group} · MIP".toString()] : [group] }
    }

    static Map defaults(int panels, boolean mip) {
        [columns: mip ? 2 : 1, cells: (0..<panels).toList()]
    }

    static String preferenceKey(int channels, boolean merge, boolean mip, List sets = null) {
        String suffix = merge && sets?.size() > 1 ? ".groups${sets.size()}" : ''
        "multichannel.figure.layout.${channels}.${merge && channels > 1}.${mip}${suffix}"
    }

    static Map load(int channels, boolean merge, boolean mip, List sets = null) {
        String value = Prefs.get(preferenceKey(channels, merge, mip, sets), '')
        if (!value) return null
        try {
            return validate(new JsonSlurper().parseText(value), panelNames(channels, merge, mip, sets).size())
        } catch (RuntimeException ex) {
            IJ.log('The saved figure layout could not be loaded. Using the default layout.')
            return null
        }
    }

    static Map validate(def layout, int panelCount) {
        if (!(layout instanceof Map) || !(layout.columns instanceof Integer) || !(layout.cells instanceof List) ||
            layout.columns < 1 || layout.columns > layout.cells.size() ||
            layout.cells.any { !(it instanceof Integer) || it < -1 || it >= panelCount } ||
            layout.cells.findAll { it >= 0 }.sort() != (0..<panelCount).toList()) {
            throw new IllegalArgumentException('The layout must include every enabled panel once.')
        }
        [columns: layout.columns, cells: layout.cells.toList()]
    }
}

class FigureExport {
    static String validatePrefix(String prefix) {
        if (!(prefix ==~ /[\p{L}\p{N}_-]{1,90}/)) {
            throw new IllegalArgumentException('Use 1–90 letters, numbers, hyphens or underscores in the ID prefix.')
        }
        prefix
    }

    static Path save(Map source, Path destination, String customPrefix, double requestedScale, boolean merge,
                     String processing = '', boolean includeMip = true, Map layout = null, List selected = null) {
        String prefix = validatePrefix(customPrefix ?: source.prefix)
        def acquisition = FigureSource.acquisition(source)
        def lutNames = FigureSource.lutNames(source.channels)
        Rectangle roi = source.area
        Double scale = scaleLength(roi.@width, source.xUm as Double, requestedScale)
        Files.createDirectories(destination)
        String id = reserve(destination, prefix)
        Path png = destination.resolve(id + '.png')
        Path txt = destination.resolve(id + '.txt')
        try {
            BufferedImage figure = render(source, acquisition, id, scale, merge, lutNames, processing, includeMip, layout, selected)
            if (!ImageIO.write(figure, 'png', png.toFile())) throw new IOException('No PNG writer is available.')
            Files.write(txt, describe(source, acquisition, id, scale, merge, lutNames, processing, includeMip, layout, selected)
                .getBytes(StandardCharsets.UTF_8))
            return png
        } catch (Exception ex) {
            try {
                Files.deleteIfExists(txt)
                Files.deleteIfExists(png)
            } catch (IOException cleanup) {
                ex.addSuppressed(cleanup)
            }
            throw ex
        }
    }

    static String reserve(Path parent, String prefix) {
        int next = 1
        Files.newDirectoryStream(parent).withCloseable { entries ->
            entries.each { Path entry ->
                String name = entry.fileName.toString().replaceFirst(/(?i)\.(png|txt)$/, '')
                if (name.regionMatches(true, 0, prefix + '-', 0, prefix.length() + 1)) {
                    String suffix = name.substring(prefix.length() + 1)
                    if (suffix.isInteger() && suffix.toInteger() >= next && suffix.toInteger() < Integer.MAX_VALUE) {
                        next = suffix.toInteger() + 1
                    }
                }
            }
        }
        while (true) {
            if (next == Integer.MAX_VALUE) throw new IOException('Choose a new ID prefix.')
            String id = prefix + '-' + next++
            if (Files.exists(parent.resolve(id))) continue
            Path png = parent.resolve(id + '.png')
            try {
                Files.createFile(png)
            } catch (FileAlreadyExistsException ignored) {
                continue
            }
            try {
                Files.createFile(parent.resolve(id + '.txt'))
                return id
            } catch (IOException ex) {
                Files.deleteIfExists(png)
                if (!(ex instanceof FileAlreadyExistsException)) throw ex
            }
        }
    }

    static Double scaleLength(int width, Double xUm, double requested) {
        if (!Double.isFinite(requested) || requested < 0) {
            throw new IllegalArgumentException('Enter a nonnegative scale-bar length in µm.')
        }
        if (xUm == null) {
            throw new IllegalArgumentException('The image has no physical X calibration. Import the original stack or set its scale in Fiji.')
        }
        double fieldWidth = width * xUm
        if (requested > 0) {
            if (requested > fieldWidth * 0.85d) {
                throw new IllegalArgumentException('The requested scale bar is too long for this field.')
            }
            return requested
        }
        double target = fieldWidth * 0.23d
        double power = Math.pow(10d, Math.floor(Math.log10(target)))
        double fraction = target / power
        power * (fraction >= 5 ? 5 : (fraction >= 2 ? 2 : 1))
    }

    static List<String> header(Map source, Map settings) {
        def parts = []
        if (source.series != null) parts << "Series ${source.series}"
        if (source.nt > 1) parts << "T ${source.t}/${source.nt}"
        parts.addAll(settings.summary)
        if (source.xUm && source.yUm) {
            parts << "${FigureSource.number(source.xUm as double)} × ${FigureSource.number(source.yUm as double)} µm/px"
        } else if (source.xUm) {
            parts << "X ${FigureSource.number(source.xUm as double)} µm/px"
        }
        parts << "${source.width} × ${source.height} px source"
        def lines = [source.file.toString(), parts.join('  ·  ')]
        Rectangle roi = source.area
        if (roi.@x != 0 || roi.@y != 0 || roi.@width != source.width || roi.@height != source.height) {
            lines << "ROI x ${roi.@x}, y ${roi.@y}  ·  ${roi.@width} × ${roi.@height} px".toString()
        }
        lines
    }

    static String displayRange(Map channel) {
        def low = Double.toString(channel.low as double).replaceFirst(/\.0(?=E|$)/, '')
        def high = Double.toString(channel.high as double).replaceFirst(/\.0(?=E|$)/, '')
        "Display Min ${low}  ·  Max ${high}"
    }

    static BufferedImage render(Map source, Map settings, String id, double scale, boolean merge,
                                List<String> lutNames, String processing, boolean includeMip = true, Map layout = null, List selected = null) {
        Rectangle roi = source.area
        int count = source.channels.size()
        merge = merge && count > 1
        def sets = merge ? MergeChoice.normalize(selected, count) : []
        int groups = count + sets.size()
        List<String> labels = ["Z ${source.z}/${source.nz}".toString()]
        if (includeMip) labels << "MIP · Z 1–${source.nz}".toString()
        int variants = labels.size()
        int panelCount = groups * variants
        boolean custom = layout != null
        Map grid = custom ? FigureLayout.validate(layout, panelCount) : FigureLayout.defaults(panelCount, includeMip)
        int columns = grid.columns
        List<List<Integer>> rows = grid.cells.collate(columns)
        final int margin = 32, gap = 20, band = 43, rowGap = 25, scaleBand = 48
        double edge = Math.min(960d, Math.sqrt(18_000_000d / (columns * rows.size())))
        double ratio = Math.min(edge / Math.max(roi.@width, roi.@height),
            Math.max(1d, 240d / Math.max(roi.@width, roi.@height)))
        int w = Math.max(1, Math.round(roi.@width * ratio) as int)
        int h = Math.max(1, Math.round(roi.@height * ratio) as int)
        int tileWidth = Math.max(350, w)
        int width = 2 * margin + columns * tileWidth + (columns - 1) * gap
        int captionWidth = custom ? tileWidth : width - 2 * margin
        def titleFont = new Font('SansSerif', Font.BOLD, 38)
        def infoFont = new Font('SansSerif', Font.PLAIN, 20)
        def info = header(source, settings)
        if (processing) info << "Processing: ${processing}".toString()
        if (infoFont.canDisplayUpTo(info.join(' ')) >= 0) {
            infoFont = new Font('Microsoft YaHei UI', Font.PLAIN, 20)
        }
        def rowFont = new Font('SansSerif', Font.BOLD, 22)
        def labelFont = new Font('SansSerif', Font.BOLD, 19)
        def measure = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics()
        def infoLines
        def groupLines
        def displayLines
        try {
            infoLines = info.collectMany { wrap(measure, infoFont, it, width - 2 * margin) }
            def names = settings.channels.collect { it.join('  ·  ') } + MergeChoice.names(sets, count)
            groupLines = names.collect { wrap(measure, rowFont, it, captionWidth) }
            displayLines = source.channels.withIndex().collect { channel, int i ->
                String text = "${displayRange(channel)}  ·  LUT ${lutNames[i]}"
                wrap(measure, infoFont, text, captionWidth - 81)
            }
            sets.each { displayLines << [] }
        } finally {
            measure.dispose()
        }
        int headerHeight = 89 + 26 * infoLines.size()
        def captionHeights = groupLines.withIndex().collect { lines, int group ->
            28 * lines.size() + 26 * displayLines[group].size()
        }
        def tops = new int[rows.size()]
        def imageTops = new int[rows.size()]
        int nextTop = headerHeight
        rows.eachWithIndex { List<Integer> cells, int row ->
            tops[row] = nextTop
            int captionHeight = cells.collect { int cell -> cell < 0 ? 0 : captionHeights[cell.intdiv(variants)] }.max()
            imageTops[row] = nextTop + captionHeight
            nextTop = imageTops[row] + h + band + scaleBand + rowGap
        }
        int height = nextTop + margin - rowGap
        def figure = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        def g = figure.createGraphics()
        int[][][] merged = new int[sets.size()][variants][w * h]
        int[] tileSlots = new int[panelCount]
        double shownBar = scale / (source.xUm as double) * w / roi.@width
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.color = new Color(246, 248, 250)
            g.fillRect(0, 0, width, height)
            g.color = new Color(21, 34, 50)
            g.font = titleFont
            g.drawString(id, margin, 53)
            g.font = infoFont
            infoLines.eachWithIndex { String line, int i -> g.drawString(line, margin, 84 + i * 26) }
            grid.cells.eachWithIndex { int cell, int slot ->
                if (cell < 0) return
                tileSlots[cell] = slot
                if (!custom && cell % variants != 0) return
                int group = cell.intdiv(variants)
                int x = margin + (slot % columns) * (tileWidth + gap)
                int y = tops[slot.intdiv(columns)]
                g.font = rowFont
                g.color = new Color(21, 34, 50)
                groupLines[group].eachWithIndex { String line, int i -> g.drawString(line, x, y + 23 + i * 28) }
                y += 28 * groupLines[group].size()
                if (group < count) {
                    g.color = new Color(66, 82, 100)
                    g.font = infoFont
                    displayLines[group].eachWithIndex { String line, int i -> g.drawString(line, x + 81, y + 19 + i * 26) }
                    lutSwatch(g, source.channels[group].colors as int[], x, y + 8)
                }
            }
            for (int group = 0; group < groups; group++) {
                def panels
                if (group < count) {
                    panels = channel(source, group, w, h, includeMip)
                    for (int variant = 0; variant < variants && merge; variant++) {
                        int[] pixels = panels[variant].getRGB(0, 0, w, h, null, 0, w)
                        for (int k = 0; k < sets.size(); k++) {
                            if (sets[k].contains(group + 1)) FigurePixels.add(merged[k][variant], pixels)
                        }
                    }
                } else {
                    panels = merged[group-count].collect { int[] rgb ->
                        def tile = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
                        tile.setRGB(0, 0, w, h, rgb, 0, w)
                        tile
                    }
                }
                for (int variant = 0; variant < variants; variant++) {
                    int slot = tileSlots[group * variants + variant]
                    int x = margin + (slot % columns) * (tileWidth + gap)
                    int y = imageTops[slot.intdiv(columns)]
                    panel(g, panels[variant] as BufferedImage, x, y, tileWidth, band, scaleBand, labels[variant],
                        labelFont, shownBar, scale)
                }
            }
        } finally {
            g.dispose()
        }
        figure
    }

    static void lutSwatch(Graphics2D g, int[] colors, int x, int y) {
        int width = 68
        for (int i = 0; i < width; i++) {
            int index = Math.round(i * (colors.length - 1) / (width - 1) as double) as int
            g.color = new Color(colors[index])
            g.fillRect(x + i, y, 1, 12)
        }
        g.color = new Color(126, 140, 155)
        g.drawRect(x - 1, y - 1, width + 1, 13)
    }

    static List<String> wrap(Graphics2D g, Font font, String line, int width) {
        def metrics = g.getFontMetrics(font)
        def breakAt = BreakIterator.getLineInstance()
        breakAt.setText(line)
        def lines = []
        String current = ''
        int start = breakAt.first()
        for (int end = breakAt.next(); end != BreakIterator.DONE; end = breakAt.next()) {
            String word = line.substring(start, end)
            if (current && metrics.stringWidth(current + word.trim()) > width) {
                lines << current.trim()
                current = ''
            }
            while (metrics.stringWidth(word.trim()) > width) {
                int cut = word.length()
                while (cut > 1 && metrics.stringWidth(word.substring(0, cut)) > width) cut--
                lines << word.substring(0, cut)
                word = word.substring(cut)
            }
            current += word
            start = end
        }
        if (current) lines << current.trim()
        lines
    }

    static List<BufferedImage> channel(Map source, int index, int width, int height, boolean includeMip = true) {
        Rectangle roi = source.area
        int pixels = Math.multiplyExact(roi.@width, roi.@height)
        float[] selected = new float[pixels]
        float[] maximum = includeMip ? new float[pixels] : null
        if (includeMip) Arrays.fill(maximum, Float.NEGATIVE_INFINITY)
        int channel = index + 1
        def image = source.image as ImagePlus
        int firstZ = includeMip ? 1 : source.z
        int lastZ = includeMip ? source.nz : source.z
        for (int z = firstZ; z <= lastZ; z++) {
            int plane = image.getStackIndex(channel, z, source.t as int)
            FigurePixels.sample(source.stack.getProcessor(plane), roi, z == source.z ? selected : null, maximum)
        }
        def display = source.channels[index]
        def planes = includeMip ? [selected, maximum] : [selected]
        planes.collect { float[] values ->
            BufferedImage raw = FigurePixels.color(values, roi.@width, roi.@height, display.colors as int[],
                display.low as double, display.high as double)
            if (width == roi.@width && height == roi.@height) return raw
            def scaled = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            def g = scaled.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g.drawImage(raw, 0, 0, width, height, null)
            } finally {
                g.dispose()
            }
            scaled
        }
    }

    static void panel(Graphics2D g, BufferedImage image, int x, int y, int tileWidth, int band, int scaleBand,
                      String label, Font font, double barPx, double microns) {
        g.color = new Color(235, 240, 245)
        g.fillRect(x, y, tileWidth, band + image.height + scaleBand)
        g.color = new Color(21, 34, 50)
        g.font = font
        g.drawString(label, x + 13, y + 29)
        int left = x + (tileWidth - image.width).intdiv(2)
        g.drawImage(image, left, y + band, null)
        String text = "${FigureSource.number(microns)} µm"
        int line = Math.max(1, Math.round(barPx) as int)
        int textWidth = g.fontMetrics.stringWidth(text)
        int right = Math.min(x + tileWidth - 12,
            Math.max(x + Math.max(line, textWidth) + 12, left + image.width - 12))
        g.drawString(text, right - textWidth, y + band + image.height + 24)
        g.fillRect(right - line, y + band + image.height + 32, line, 4)
    }

    static String describe(Map source, Map settings, String id, double scale, boolean merge,
                           List<String> lutNames, String processing, boolean includeMip = true, Map layout = null, List selected = null) {
        Rectangle roi = source.area
        def sets = merge && source.channels.size() > 1 ? MergeChoice.normalize(selected, source.channels.size()) : []
        def lines = [
            "Figure ID: ${id}", "Source: ${source.sourcePath}", "Window title: ${source.title}",
            "Series (1-based): ${source.series ?: 'not recorded'}", "Z: ${source.z}/${source.nz}",
            "T: ${source.t}/${source.nt}",
            includeMip ? "MIP (raw maximum per pixel): Z 1–${source.nz}" : 'Projection: off',
            "ROI (zero-based x, y, width, height): ${roi.@x}, ${roi.@y}, ${roi.@width}, ${roi.@height}",
            "Scale bar: ${FigureSource.number(scale)} µm",
            "Pixel size: X ${source.xUm} µm, Y ${source.yUm ?: 'not recorded'} µm",
            "Fiji storage: ${source.bitDepth}-bit",
            settings.usedOme ? "OME acquisition: ${header(source, settings)[1]}" :
                'OME acquisition metadata unavailable for this series.',
            "Merge: ${sets ? 'additive display colors of ' + sets.collect { MergeChoice.label(it, source.channels.size()) }.join(' | ') : 'omitted'}"
        ]
        if (layout != null) {
            def names = FigureLayout.panelNames(source.channels.size(), merge, includeMip, sets)
            lines << "Layout: ${layout.columns} columns"
            layout.cells.collate(layout.columns as int).eachWithIndex { cells, int i ->
                lines << "Layout row ${i + 1}: ${cells.collect { it < 0 ? 'blank' : names[it] }.join(' | ')}"
            }
        }
        if (processing) lines << "Processing (user entry): ${processing}"
        settings.channels.eachWithIndex { labels, int i ->
            def channel = source.channels[i]
            lines << "${labels.join(' | ')} | Fiji display min ${channel.low}, max ${channel.high} | LUT ${lutNames[i]}"
            if (lutNames[i] == 'Custom') {
                String rgb = channel.colors.collect { String.format(Locale.ROOT, '%06X', it) }.join(' ')
                lines << "C${i + 1} custom LUT (hex RGB, entries 0–255): ${rgb}"
            }
        }
        if (source.info) lines.addAll(['', 'Original Fiji/Bio-Formats Info', source.info])
        lines.join('\n') + '\n'
    }
}

class FigureLayoutEditor {
    static Map show(JDialog parent, List<String> names, boolean mip, Map savedLayout) {
        Map defaults = FigureLayout.defaults(names.size(), mip)
        Map start = savedLayout ?: defaults
        List<Integer> cells = start.cells.toList()
        def dialog = new JDialog(parent, 'Figure Layout', true)
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        JPanel content = new JPanel(new BorderLayout(12, 8))
        content.border = BorderFactory.createEmptyBorder(10, 12, 10, 12)

        def columnModel = new SpinnerNumberModel(start.columns as int, 1, cells.size(), 1)
        def columns = new JSpinner(columnModel)
        def columnLabel = new JLabel('Columns')
        columnLabel.labelFor = columns
        content.add(FigurePanel.line(columnLabel, columns), BorderLayout.NORTH)
        def model = new DefaultListModel<String>()
        def order = new JList<String>(model)
        order.selectionMode = ListSelectionModel.SINGLE_SELECTION
        order.accessibleContext.accessibleName = 'Panel order'
        def orderScroll = new JScrollPane(order)
        orderScroll.preferredSize = new Dimension(164, 224)
        def preview = new JPanel()
        def previewScroll = new JScrollPane(preview)
        previewScroll.preferredSize = new Dimension(430, 224)
        JPanel editor = new JPanel(new BorderLayout(10, 0))
        editor.add(orderScroll, BorderLayout.WEST)
        editor.add(previewScroll, BorderLayout.CENTER)
        content.add(editor, BorderLayout.CENTER)

        def earlier = new JButton('Move earlier')
        def later = new JButton('Move later')
        def insert = new JButton('Insert blank')
        insert.toolTipText = 'Insert a blank before the selected panel.'
        def remove = new JButton('Remove blank')
        def reset = new JButton('Default')
        def apply = new JButton('Use layout')
        def cancel = new JButton('Cancel')
        JPanel actions = new JPanel(new BorderLayout())
        actions.add(FigurePanel.line(earlier, later, insert, remove), BorderLayout.NORTH)
        actions.add(FigurePanel.line(reset, apply, cancel), BorderLayout.SOUTH)
        content.add(actions, BorderLayout.SOUTH)
        dialog.contentPane.add(content)

        def syncSelection = {
            int index = order.selectedIndex
            earlier.enabled = index > 0
            later.enabled = index >= 0 && index < cells.size() - 1
            remove.enabled = index >= 0 && cells[index] == -1
            preview.components.eachWithIndex { component, int i ->
                if (component instanceof JToggleButton) component.selected = i == index
            }
        }
        def redrawGrid = {
            int width = columns.value as int
            preview.removeAll()
            preview.layout = new GridLayout(0, width, 5, 5)
            cells.eachWithIndex { int cell, int index ->
                def button = new JToggleButton(cell < 0 ? 'Blank' : names[cell])
                button.addActionListener { order.selectedIndex = index; syncSelection() }
                preview.add(button)
            }
            int rowCount = (cells.size() + width - 1).intdiv(width)
            int empty = rowCount * width - cells.size()
            empty.times { preview.add(new JLabel()) }
            preview.preferredSize = new Dimension(Math.max(360, width * 108), Math.max(48, rowCount * 50))
            syncSelection()
            preview.revalidate()
            preview.repaint()
        }
        def updateOrder = { int index ->
            if ((columns.value as int) > cells.size()) columns.value = cells.size()
            columnModel.maximum = cells.size()
            model.removeAllElements()
            cells.each { int cell -> model.addElement(cell < 0 ? 'Blank' : names[cell]) }
            order.selectedIndex = index
            order.ensureIndexIsVisible(index)
            redrawGrid()
        }
        order.addListSelectionListener { syncSelection() }
        columns.addChangeListener { redrawGrid() }
        earlier.addActionListener {
            int index = order.selectedIndex
            Collections.swap(cells, index, index - 1)
            updateOrder(index - 1)
        }
        later.addActionListener {
            int index = order.selectedIndex
            Collections.swap(cells, index, index + 1)
            updateOrder(index + 1)
        }
        insert.addActionListener {
            int index = order.selectedIndex >= 0 ? order.selectedIndex : cells.size()
            cells.add(index, -1)
            updateOrder(index)
        }
        remove.addActionListener {
            int index = order.selectedIndex
            cells.removeAt(index)
            updateOrder(Math.min(index, cells.size() - 1))
        }
        reset.addActionListener {
            cells = defaults.cells.toList()
            columns.value = defaults.columns
            updateOrder(0)
        }
        Map result = null
        apply.addActionListener {
            try {
                columns.commitEdit()
                result = FigureLayout.validate([columns: columns.value, cells: cells], names.size())
                dialog.dispose()
            } catch (java.text.ParseException ex) {
                JOptionPane.showMessageDialog(dialog, 'Enter a valid column count.', 'Figure Layout',
                    JOptionPane.WARNING_MESSAGE)
            }
        }
        cancel.addActionListener { dialog.dispose() }
        updateOrder(0)
        dialog.pack()
        dialog.setLocationRelativeTo(parent)
        dialog.visible = true
        result
    }
}

class MergeChoice {
    static String label(List selected, int count) {
        selected == null || selected.size() == count ? 'all channels (' + (1..count).collect { 'C' + it }.join(' + ') + ')' :
            selected.collect { 'C' + it }.join(' + ')
    }

    static List<Integer> load(int count) {
        String value = Prefs.get('multichannel.figure.mergeIds.' + count, '')
        def ids = value.tokenize(',')
        (1..count).findAll { !value || ids.contains(it.toString()) }
    }

    static List normalize(List selected, int count) {
        if (selected == null) return [(1..count).toList()]
        def sets = selected && selected[0] instanceof List ? selected : [selected]
        if (sets.any { ids -> !(ids instanceof List) || !ids ||
                ids.any { !(it instanceof Integer) || it < 1 || it > count } })
            throw new IllegalArgumentException('Select at least one channel in each group.')
        def result = sets.collect { it.unique(false).sort(false) }
        if (result.unique(false).size() != result.size())
            throw new IllegalArgumentException('Choose different channels for each group.')
        result
    }

    static List names(List sets, int count) {
        sets.withIndex().collect { ids, i ->
            (sets.size() > 1 ? "Merge ${i+1} · " : 'Merge · ') + label(ids, count)
        }
    }

    static List groups(int count) {
        String value = Prefs.get('multichannel.figure.mergeGroups.' + count, '')
        try {
            return normalize(value ? new JsonSlurper().parseText(value) as List : load(count), count)
        } catch (RuntimeException ex) {
            IJ.log('Invalid merge preferences. Using all channels.')
            return normalize(null, count)
        }
    }

    static String choose(Window parent, int count) {
        def rows = groups(count)
        def grid = new JPanel()
        def scroll = new JScrollPane(grid)
        scroll.preferredSize = new Dimension(Math.min(790, 250 + count*68), 220)
        def add = new JButton('Add merge')
        def reset = new JButton('Reset to all channels')
        def boxes = []
        def read = {
            boxes.collect { row -> (1..count).findAll { row[it-1].selected } }
        }
        Closure rebuild
        rebuild = {
            grid.removeAll()
            boxes.clear()
            grid.layout = new GridLayout(0, 1, 0, 3)
            rows.eachWithIndex { ids, i ->
                def line = new JPanel(new FlowLayout(FlowLayout.LEFT))
                line.add(new JLabel("Merge ${i+1}"))
                def checks = (1..count).collect { c ->
                    def box = new JCheckBox('C'+c, ids.contains(c))
                    line.add(box)
                    box
                }
                boxes << checks
                def all = new JButton('All')
                all.addActionListener { checks.each { it.selected = true } }
                line.add(all)
                def remove = new JButton('Remove')
                remove.enabled = rows.size() > 1
                remove.addActionListener {
                    rows = read()
                    rows.remove(i as int)
                    rebuild()
                }
                line.add(remove)
                grid.add(line)
            }
            grid.revalidate()
            grid.repaint()
        }
        add.addActionListener {
            rows = read() + [[]]
            rebuild()
            SwingUtilities.invokeLater { scroll.verticalScrollBar.value = scroll.verticalScrollBar.maximum }
        }
        reset.addActionListener { rows = normalize(null, count); rebuild() }
        rebuild()
        def actions = new JPanel()
        actions.add(add)
        actions.add(reset)
        Object[] fields = ['One row per merge. Individual channels are retained.', scroll, actions]
        while (JOptionPane.showConfirmDialog(parent, fields, 'Merge channels',
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            try {
                def result = normalize(read(), count)
                Prefs.set('multichannel.figure.mergeGroups.' + count, JsonOutput.toJson(result))
                return result.size() == 1 ? label(result[0], count) : "${result.size()} groups"
            } catch (IllegalArgumentException ex) {
                JOptionPane.showMessageDialog(parent, ex.message)
            }
        }
        null
    }
}

class MovieFrames extends ij.VirtualStack {
    private Map src, spec
    private int frameWidth, frameHeight

    static BufferedImage footer(Map source, Map spec, List names, int width) {
        def font = new Font('SansSerif', Font.PLAIN, 18)
        if (spec.processing && font.canDisplayUpTo(spec.processing as String) >= 0)
            font = new Font('Microsoft YaHei UI', Font.PLAIN, 18)
        def measure = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics()
        def rows = []
        try {
            spec.ids.each { int c ->
                def ch = source.channels[c-1]
                String label = "C${c}  ·  ${FigureExport.displayRange(ch)}  ·  LUT ${names[c-1]}"
                FigureExport.wrap(measure, font, label, width-106).eachWithIndex { text, i ->
                    rows << [text:text, x:94, colors:i == 0 ? ch.colors : null]
                }
            }
            if (spec.processing) FigureExport.wrap(measure, font, 'Processing: ' + spec.processing, width-26).each {
                rows << [text:it, x:13]
            }
        } finally { measure.dispose() }
        def band = new BufferedImage(width, 16 + rows.size()*28, BufferedImage.TYPE_INT_RGB)
        def g = band.createGraphics()
        try {
            g.color = new Color(246,248,250)
            g.fillRect(0,0,width,band.height)
            g.font = font
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            rows.eachWithIndex { row, i ->
                if (row.colors) FigureExport.lutSwatch(g, row.colors as int[], 13, 15+i*28)
                g.color = new Color(21,34,50)
                g.drawString(row.text as String, row.x as int, 28+i*28)
            }
        } finally { g.dispose() }
        band
    }

    static String metadata(Map src, Map spec, List names, Double scale, int w, int h) {
        Rectangle r = src.area
        def lines = ["Source: ${src.sourcePath}", "Series: ${src.series ?: 'not recorded'}",
            "Z: ${spec.axis == 'Z' ? spec.first + '-' + spec.last : src.z}/${src.nz}",
            "T: ${spec.axis == 'T' ? spec.first + '-' + spec.last : src.t}/${src.nt}",
            "Playback: ${spec.axis}, ${spec.fps} FPS, ${spec.last-spec.first+1} frames, MJPEG quality 95",
            "ROI (zero-based x,y,width,height): ${r.@x}, ${r.@y}, ${r.@width}, ${r.@height}",
            "Rendered image: ${w} x ${h} px (bilinear if resized)",
            "Scale bar: ${scale == null ? 'uncalibrated' : scale + ' µm'}",
            "Projection: off", "Merge: ${spec.ids.size()>1 ? 'additive' : 'off'}",
            "Fiji storage: ${src.bitDepth}-bit"]
        spec.ids.each { int c ->
            def ch = src.channels[c-1]
            lines << "C${c} | ${FigureExport.displayRange(ch)} | LUT ${names[c-1]}"
            if (names[c-1] == 'Custom') lines << 'LUT RGB: ' + ch.colors.collect {
                String.format(Locale.ROOT, '%06X', it)
            }.join(' ')
        }
        lines << "Processing (user entry): ${spec.processing ?: 'not recorded'}"
        lines.join('\n') + '\n'
    }

    static BufferedImage fileBand(List lines, int width) {
        def font = new Font('SansSerif', Font.PLAIN, 17)
        if (font.canDisplayUpTo(lines.join(' ')) >= 0)
            font = new Font('Microsoft YaHei UI', Font.PLAIN, 17)
        def measure = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics()
        def rows = []
        try {
            lines.eachWithIndex { line, index ->
                Font style = index == 0 ? font.deriveFont(Font.BOLD, 20f) : font
                FigureExport.wrap(measure, style, line.toString(), width-26).each {
                    rows << [text:it, font:style]
                }
            }
        } finally { measure.dispose() }
        def band = new BufferedImage(width, 16 + rows.size()*26, BufferedImage.TYPE_INT_RGB)
        def g = band.createGraphics()
        try {
            g.color = new Color(246,248,250)
            g.fillRect(0,0,width,band.height)
            g.color = new Color(21,34,50)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            rows.eachWithIndex { row, i ->
                g.font = row.font
                g.drawString(row.text as String, 13, 28+i*26)
            }
        } finally { g.dispose() }
        band
    }

    MovieFrames(Map source, Map options, int w, int h) {
        super(options.footer.width as int, h + 92 + options.footer.height + options.top.height, options.last - options.first + 1, '24-bit')
        src = source
        spec = options
        frameWidth = w
        frameHeight = h
    }

    @Override
    ImageProcessor getProcessor(int n) {
        int pos = spec.first + n - 1
        Map view = src + [(spec.axis == 'Z' ? 'z' : 't'): pos]
        int w = frameWidth, h = frameHeight
        int[] rgb = new int[w * h]
        for (int c : spec.ids) {
            def tile = FigureExport.channel(view, c - 1, w, h, false)[0]
            FigurePixels.add(rgb, tile.getRGB(0, 0, w, h, null, 0, w))
        }
        def tile = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        tile.setRGB(0, 0, w, h, rgb, 0, w)
        def page = new BufferedImage(getWidth(), getHeight(), BufferedImage.TYPE_INT_RGB)
        def g = page.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.drawImage(spec.top as BufferedImage, 0, 0, null)
            g.translate(0, spec.top.height as int)
            String label = "Z ${view.z}/${view.nz}    T ${view.t}/${view.nt}    " + spec.ids.collect { 'C' + it }.join('+')
            int size = 19
            while (size > 9 && g.getFontMetrics(new Font('SansSerif', Font.BOLD, size)).stringWidth(label) > getWidth()-26) size--

            if (spec.scale == null) {
                g.color = new Color(235,240,245)
                g.fillRect(0,0,getWidth(),getHeight())
                g.color = new Color(21,34,50)
                g.font = new Font('SansSerif', Font.BOLD, size)
                g.drawString(label, 13, 29)
                g.drawImage(tile, (getWidth()-w).intdiv(2), 44, null)
                g.drawString('Uncalibrated', 13, h+76)
            } else FigureExport.panel(g, tile, 0, 0, getWidth(), 44, 48, label,
                new Font('SansSerif', Font.BOLD, size), spec.pixels as double, spec.scale as double)
            g.drawImage(spec.footer as BufferedImage, 0, h+92, null)
        } finally { g.dispose() }
        return new ij.process.ColorProcessor(page)
    }

    static Map choose(Window parent, Map src, List ids, boolean merge) {
        if (src.nz < 2 && src.nt < 2) throw new IllegalArgumentException('Video requires multiple Z slices or time points.')
        def axes = ['Z','T'].findAll { it == 'Z' ? src.nz > 1 : src.nt > 1 }
        def axis = new JComboBox(axes as String[])
        def first = new JSpinner()
        def last = new JSpinner()
        def fixed = new JLabel()
        def reset = {
            boolean z = axis.selectedItem == 'Z'
            int limit = z ? src.nz : src.nt
            first.model = new SpinnerNumberModel(1, 1, limit, 1)
            last.model = new SpinnerNumberModel(limit, 1, limit, 1)
            fixed.text = z ? "Fixed T = ${src.t}" : "Fixed Z = ${src.z}"
        }
        reset()
        axis.addActionListener { reset() }
        def fps = new JSpinner(new SpinnerNumberModel(5, 1, 120, 1))
        def names = (1..src.channels.size()).collect { 'C' + it }
        def sets = MergeChoice.normalize(ids, src.channels.size())
        def options = sets + (1..src.channels.size()).collect { [it] }
        def choices = new JComboBox((MergeChoice.names(sets, src.channels.size()) + names) as String[])
        choices.selectedIndex = merge && names.size() > 1 ? 0 : sets.size() - 1 + src.image.getC()
        Object[] fields = ['Play axis', axis, fixed, 'First frame (inclusive)', first,
            'Last frame (inclusive)', last, 'Playback FPS', fps, 'Video channels', choices,
            'AVI (MJPEG) · current ROI · no projection']
        while (JOptionPane.showConfirmDialog(parent, fields, 'Export video', JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            try {
                [first,last,fps].each { it.commitEdit() }
                if (first.value < last.value) return [axis:axis.selectedItem, first:first.value,
                    last:last.value, fps:fps.value, ids:options[choices.selectedIndex]]
            } catch (java.text.ParseException ignored) { /* show range warning below */ }
            JOptionPane.showMessageDialog(parent, 'Enter valid values and select at least two frames in ascending order.')
        }
        null
    }

    static Path save(Map src, Path dir, String prefix, double requested, Map spec) {
        int max = spec.axis == 'Z' ? src.nz : src.nt
        if (!(spec.axis in ['Z','T']) || spec.first < 1 || spec.last > max || spec.first >= spec.last ||
            spec.fps < 1 || spec.fps > 120 || !spec.ids || spec.ids.any { it < 1 || it > src.channels.size() })
            throw new IllegalArgumentException('Invalid video range, channels or FPS.')
        Rectangle area = src.area
        Double scale = src.xUm == null && requested == 0 ? null : FigureExport.scaleLength(area.@width, src.xUm as Double, requested)
        double ratio = Math.min(1d, 1600d / Math.max(area.@width, area.@height))
        int w = Math.max(2, 2 * (int)Math.round(area.@width * ratio / 2))
        int h = Math.max(2, 2 * (int)Math.round(area.@height * ratio / 2))
        def names = FigureSource.lutNames(src.channels)
        def band = footer(src, spec, names, Math.max(512,w))
        def details = metadata(src, spec, names, scale, w, h)
        def acquisition = FigureSource.acquisition(src)
        def info = FigureExport.header(src + [nt:1], acquisition)
        details = "File: ${src.file}\nWindow: ${src.title}\n" + info.drop(1).join('\n') + '\n' + details
        Files.createDirectories(dir)
        String fixed = spec.axis == 'Z' ? "T${src.t}" : "Z${src.z}"
        String base = FigureExport.validatePrefix(prefix ?: src.prefix) +
            "-${spec.axis}${spec.first}-${spec.last}-${fixed}"
        Path tmp = Files.createTempFile(dir, 'movie-', '.avi')
        try {
            int i = 1
            while (true) {
                String id = base + '-' + i++
                Path out = dir.resolve(id + '.avi')
                Path txt = dir.resolve(id + '.txt')
                if (Files.exists(out)) continue
                try { Files.createFile(txt) }
                catch (FileAlreadyExistsException ignored) { continue }
                try {
                    def top = fileBand([id] + info, band.width)
                    def frames = new MovieFrames(src, spec + [top:top, footer:band, scale:scale, pixels:scale == null ? 0d : scale / src.xUm * w / area.@width], w, h)
                    def movie = new ImagePlus('Video', frames)
                    movie.calibration.fps = spec.fps
                    movie.calibration.frameInterval = 1d / spec.fps
                    new ij.plugin.filter.AVI_Writer().writeImage(movie, tmp.toString(), ij.plugin.filter.AVI_Writer.JPEG_COMPRESSION, 95)
                    Files.write(txt, ("Video ID: " + id + '\n' + details).getBytes(StandardCharsets.UTF_8))
                    return Files.move(tmp, out)
                } catch (Exception ex) {
                    Files.deleteIfExists(txt)
                    if (!(ex instanceof FileAlreadyExistsException)) throw ex
                }
            }
        } finally { Files.deleteIfExists(tmp) }
    }
}

class FigurePanel {
    static final String NAME = 'fiji.multichannel.figure'
    static final String PREF = 'multichannel.figure'

    static void show() {
        Window existing = Window.getWindows().find { it.name == NAME && it.displayable }
        if (existing != null) {
            existing.setVisible(true)
            existing.toFront()
            return
        }
        def dialog = new JDialog(IJ.getInstance(), 'Export Multichannel Figure', false)
        dialog.name = NAME
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE

        def defaultFolder = new File(System.getProperty('user.home'), 'Fiji-Figures')
        def output = new JTextField(Prefs.get(PREF + '.directory', defaultFolder.path), 35)
        def browse = new JButton('Browse…')
        def prefix = new JTextField('', 15)
        def scale = new JTextField(Prefs.get(PREF + '.scale', '0'), 8)
        def merge = new JCheckBox('Include merge', Prefs.get(PREF + '.merge', true))
        def mip = new JCheckBox('Include MIP', Prefs.get(PREF + '.mip', true))
        mip.toolTipText = 'Include a maximum intensity projection of the full Z stack.'
        def processing = new JTextField('', 26)
        processing.toolTipText = 'Optional, for example: Rolling ball 50 px; Gaussian blur σ 1 px'
        def savePreset = new JButton('Save display preset')
        savePreset.toolTipText = 'Save the current image’s channel Min/Max and LUT as the active preset.'
        def applyPreset = new JButton('Apply display preset')
        applyPreset.toolTipText = 'Apply Min/Max and LUT to the current image. Match channels when the image has fewer.'
        def importPreset = new JButton('Import preset…')
        importPreset.toolTipText = 'Load a display preset JSON file and make it the active preset.'
        def exportPreset = new JButton('Export preset…')
        exportPreset.toolTipText = 'Save the active display preset as a reusable JSON file.'
        def presetLabel = new JLabel()
        def chooseMerge = new JButton('Merge channels…')
        def layoutButton = new JButton('Layout…')
        def video = new JButton('Export video…')
        def export = new JButton('Export current view')
        def status = new JLabel('Select a stack and Z in Fiji. A rectangle crops the field.')

        Map preset = DisplayPreset.load()
        File presetDirectory
        def showPreset = {
            String title = preset?.title
            presetLabel.text = preset ? "Preset: ${title.take(53)}${title.length() > 53 ? '…' : ''} · ${preset.channels.size()} ch" :
                'No display preset saved'
            presetLabel.toolTipText = title
            applyPreset.enabled = preset != null
            exportPreset.enabled = preset != null
        }
        showPreset()

        def content = new JPanel()
        content.layout = new BoxLayout(content, BoxLayout.Y_AXIS)
        content.border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
        content.add(line(new JLabel('Save to'), output, browse))
        content.add(line(new JLabel('ID prefix (blank = auto)'), prefix))
        content.add(line(new JLabel('Scale bar (µm, 0 = auto)'), scale, merge, mip))
        content.add(line(new JLabel('Processing notes'), processing))
        content.add(line(savePreset, applyPreset, importPreset, exportPreset))
        content.add(line(presetLabel))
        content.add(line(chooseMerge, layoutButton, video, export))
        content.add(line(status))
        dialog.contentPane.add(content, BorderLayout.CENTER)
        dialog.rootPane.defaultButton = export
        dialog.pack()
        dialog.minimumSize = new Dimension(dialog.width, dialog.height)
        dialog.setLocationRelativeTo(IJ.getInstance())

        savePreset.addActionListener {
            try {
                preset = DisplayPreset.save(WindowManager.getCurrentImage())
                showPreset()
                status.text = 'Saved display preset.'
            } catch (IllegalArgumentException ex) {
                JOptionPane.showMessageDialog(dialog, ex.message, 'Display preset', JOptionPane.WARNING_MESSAGE)
            }
        }
        applyPreset.addActionListener {
            try {
                ImagePlus image = WindowManager.getCurrentImage()
                DisplayPreset.requireCompatibleImage(image, preset)
                List<Integer> channelMap = null
                if (image.nChannels < preset.channels.size()) {
                    channelMap = choosePresetChannels(dialog, image.nChannels, preset)
                    if (channelMap == null) return
                }
                DisplayPreset.apply(image, preset, channelMap)
                status.text = 'Applied display preset to the current image.'
            } catch (IllegalArgumentException ex) {
                JOptionPane.showMessageDialog(dialog, ex.message, 'Display preset', JOptionPane.WARNING_MESSAGE)
            }
        }
        importPreset.addActionListener {
            def chooser = presetChooser(presetDirectory, output.text.trim())
            chooser.dialogTitle = 'Import Display Preset'
            if (chooser.showOpenDialog(dialog) != JFileChooser.APPROVE_OPTION) return
            try {
                preset = DisplayPreset.importFile(chooser.selectedFile.toPath())
                presetDirectory = chooser.selectedFile.absoluteFile.parentFile
                showPreset()
                status.text = 'Imported display preset.'
                status.toolTipText = chooser.selectedFile.path
            } catch (IOException | IllegalArgumentException ex) {
                JOptionPane.showMessageDialog(dialog, ex.message, 'Import Display Preset', JOptionPane.WARNING_MESSAGE)
            }
        }
        exportPreset.addActionListener {
            def chooser = presetChooser(presetDirectory, output.text.trim())
            chooser.dialogTitle = 'Export Display Preset'
            chooser.selectedFile = new File(chooser.currentDirectory, DisplayPreset.suggestedFilename(preset.title))
            if (chooser.showSaveDialog(dialog) != JFileChooser.APPROVE_OPTION) return
            File file = chooser.selectedFile.absoluteFile
            if (!file.name.toLowerCase(Locale.ROOT).endsWith('.json')) {
                file = new File(file.parentFile, file.name + DisplayPreset.SUFFIX)
            }
            try {
                Path saved = DisplayPreset.exportFile(file.toPath(), preset)
                presetDirectory = file.parentFile
                status.text = "Exported ${saved.fileName}"
                status.toolTipText = saved.toString()
            } catch (FileAlreadyExistsException ex) {
                JOptionPane.showMessageDialog(dialog, 'A file with that name already exists. Choose a different name.',
                    'Export Display Preset', JOptionPane.WARNING_MESSAGE)
            } catch (IOException | IllegalArgumentException ex) {
                JOptionPane.showMessageDialog(dialog, ex.message, 'Export Display Preset', JOptionPane.WARNING_MESSAGE)
            }
        }
        browse.addActionListener {
            def chooser = new JFileChooser(new File(output.text.trim()).absoluteFile.parentFile)
            chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            if (chooser.showOpenDialog(dialog) == JFileChooser.APPROVE_OPTION) output.text = chooser.selectedFile.path
        }
        chooseMerge.addActionListener {
            int count = WindowManager.getCurrentImage()?.nChannels ?: 0
            if (count < 2) {
                JOptionPane.showMessageDialog(dialog, 'Select a multichannel image first.')
                return
            }
            String choice = MergeChoice.choose(dialog, count)
            if (choice) {
                merge.selected = true
                status.text = "Merge ($count ch): $choice"
            }
        }
        layoutButton.addActionListener {
            ImagePlus image = WindowManager.getCurrentImage()
            if (image == null) {
                JOptionPane.showMessageDialog(dialog, 'Open or select an image first.', 'Figure Layout',
                    JOptionPane.WARNING_MESSAGE)
                return
            }
            boolean includeMerge = merge.selected
            boolean includeMip = mip.selected
            def combos = MergeChoice.groups(image.nChannels)
            def names = FigureLayout.panelNames(image.nChannels, includeMerge, includeMip, combos)
            Map saved = FigureLayout.load(image.nChannels, includeMerge, includeMip, combos)
            Map chosen = FigureLayoutEditor.show(dialog, names, includeMip, saved)
            if (chosen != null) {
                String key = FigureLayout.preferenceKey(image.nChannels, includeMerge, includeMip, combos)
                boolean standard = chosen == FigureLayout.defaults(names.size(), includeMip)
                Prefs.set(key, standard ? '' : JsonOutput.toJson(chosen))
                status.text = standard ? 'Default layout selected.' : "Layout saved · ${chosen.columns} columns"
            }
        }
        def startExport = { boolean isVideo ->
            Map movieSpec = null
            Path destination
            Map source
            double bar
            try {
                source = FigureSource.snapshot(WindowManager.getCurrentImage())
                if (!output.text.trim()) throw new IllegalArgumentException('Choose an output folder.')
                if (!scale.text.trim().isDouble()) throw new IllegalArgumentException('Enter a scale-bar length in µm or 0 for auto.')
                bar = scale.text.trim().toDouble()
                destination = new File(output.text.trim()).absoluteFile.toPath().normalize()
                if (prefix.text.trim()) FigureExport.validatePrefix(prefix.text.trim())
                if (isVideo) {
                    movieSpec = MovieFrames.choose(dialog, source, MergeChoice.groups(source.channels.size()), merge.selected)
                    if (!movieSpec) return
                }
            } catch (IllegalArgumentException ex) {
                status.text = 'Check the current view or export settings.'
                JOptionPane.showMessageDialog(dialog, ex.message, 'Export Multichannel Figure', JOptionPane.WARNING_MESSAGE)
                return
            }
            String requestedPrefix = prefix.text.trim()
            String processingNotes = processing.text.trim()
            boolean includeMerge = merge.selected
            boolean includeMip = mip.selected
            def mergeIds = MergeChoice.groups(source.channels.size())
            Map layout = FigureLayout.load(source.channels.size(), includeMerge, includeMip, mergeIds)
            def settingsControls = [video, export, browse, output, prefix, scale, merge, mip, processing, savePreset, importPreset,
                                    chooseMerge, layoutButton]
            settingsControls.each { it.enabled = false }
            applyPreset.enabled = false
            exportPreset.enabled = false
            status.text = isVideo ? "Exporting video…" : "Exporting Z ${source.z}/${source.nz}…"
            def worker = new SwingWorker<Path, Void>() {
                @Override
                protected Path doInBackground() {
                    def image = source.image as ImagePlus
                    if (!image.lockSilently()) throw new IllegalStateException('This image is busy. Retry when Fiji finishes.')
                    try {
                        if (isVideo) return MovieFrames.save(source, destination, requestedPrefix, bar, movieSpec + [processing:processingNotes])
                        return FigureExport.save(source, destination, requestedPrefix, bar, includeMerge, processingNotes,
                            includeMip, layout, mergeIds)
                    } finally {
                        image.unlock()
                    }
                }

                @Override
                protected void done() {
                    settingsControls.each { it.enabled = true }
                    applyPreset.enabled = preset != null
                    exportPreset.enabled = preset != null
                    try {
                        Path png = get()
                        status.text = "Saved ${png.fileName}"
                        status.toolTipText = png.toString()
                        if (!isVideo) processing.text = ''
                        IJ.showStatus(status.text)
                        Prefs.set(PREF + '.directory', destination.toString())
                        Prefs.set(PREF + '.scale', scale.text.trim())
                        Prefs.set(PREF + '.merge', includeMerge)
                        Prefs.set(PREF + '.mip', includeMip)
                    } catch (Exception ex) {
                        def cause = ex.cause ?: ex
                        status.text = 'Export failed.'
                        JOptionPane.showMessageDialog(dialog, cause.message ?: cause.toString(),
                            'Export Multichannel Figure', JOptionPane.ERROR_MESSAGE)
                    }
                }
            }
            worker.execute()
        }
        video.addActionListener { startExport(true) }
        export.addActionListener { startExport(false) }
        dialog.visible = true
    }

    static List<Integer> choosePresetChannels(JDialog parent, int targetCount, Map preset) {
        def lutNames = FigureSource.lutNames(preset.channels)
        def options = ['Select preset channel…'] + preset.channels.withIndex().collect { channel, int index ->
            "C${index + 1} · ${lutNames[index]} · ${FigureExport.displayRange(channel)}".toString()
        }
        def dialog = new JDialog(parent, 'Match Preset Channels', true)
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        def content = new JPanel()
        content.layout = new BoxLayout(content, BoxLayout.Y_AXIS)
        content.border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        content.add(line(new JLabel("Choose a preset channel for each of the ${targetCount} target channels.")))
        def rows = new JPanel()
        rows.layout = new BoxLayout(rows, BoxLayout.Y_AXIS)
        def selectors = (1..targetCount).collect { int channel ->
            def selector = new JComboBox<String>(options as String[])
            rows.add(line(new JLabel("Target C${channel}"), selector))
            selector
        }
        def scroll = new JScrollPane(rows)
        scroll.border = BorderFactory.createEmptyBorder()
        Dimension size = rows.preferredSize
        scroll.preferredSize = new Dimension(size.@width + 20, Math.min(size.@height, 320))
        content.add(scroll)
        def apply = new JButton('Apply mapped preset')
        def cancel = new JButton('Cancel')
        def status = new JLabel(' ')
        content.add(line(status))
        content.add(line(apply, cancel))
        dialog.contentPane.add(content)
        List<Integer> result = null
        apply.enabled = false
        selectors.each { selector ->
            selector.addActionListener {
                def selected = selectors.collect { it.selectedIndex }.findAll { it > 0 }
                boolean distinct = selected.toSet().size() == selected.size()
                apply.enabled = distinct && selected.size() == targetCount
                status.text = distinct ? ' ' : 'Use each preset channel once.'
            }
        }
        apply.addActionListener {
            result = selectors.collect { it.selectedIndex - 1 }
            dialog.dispose()
        }
        cancel.addActionListener { dialog.dispose() }
        dialog.rootPane.defaultButton = apply
        dialog.pack()
        dialog.setLocationRelativeTo(parent)
        dialog.visible = true
        result
    }

    static JFileChooser presetChooser(File recent, String output) {
        File folder = recent ?: new File(output).absoluteFile
        if (!folder.isDirectory()) folder = folder.parentFile
        def chooser = new JFileChooser(folder)
        chooser.fileFilter = new FileNameExtensionFilter('Fiji display preset (*.json)', 'json')
        chooser.acceptAllFileFilterUsed = false
        chooser
    }

    static JPanel line(JComponent... controls) {
        def row = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4))
        controls.each { row.add(it) }
        row
    }
}

SwingUtilities.invokeLater { FigurePanel.show() }
