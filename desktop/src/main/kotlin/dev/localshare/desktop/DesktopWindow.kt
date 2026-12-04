package dev.localshare.desktop

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.localshare.core.*
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.*
import javax.swing.border.EmptyBorder

class DesktopWindow(val controller: DesktopController) : JFrame("LocalShare") {
    private val backgroundColor = Color(14, 25, 19)
    private val cardColor = Color(31, 54, 39)
    private val foregroundColor = Color(221, 235, 222)
    private val accentColor = Color(163, 211, 183)
    private val connection = JComboBox<LanAddress>()
    val startButton = JButton("Start server")
    val textInput = JTextArea(4, 25)
    val shareButton = JButton("Share text")
    private val status = JLabel("Starting…")
    private val address = JTextField().apply { isEditable = false }
    private val pin = JLabel(" ")
    private val qr = JLabel().apply { horizontalAlignment = SwingConstants.CENTER }
    private val expires = JLabel(" ")
    private val pairingPanel = JPanel(BorderLayout(8, 0))
    private val quota = JLabel(" ")
    private val activity = JLabel(" ")
    private val historyModel = DefaultListModel<ShareItem>()
    private val history = JList(historyModel)
    private val clientModel = DefaultListModel<Client>()
    private val clients = JList(clientModel)
    private val transferModel = DefaultListModel<Transfer>()
    private val transfers = JList(transferModel)
    private val transferProgress = JProgressBar(0, 100).apply { isStringPainted = true; string = "No active transfer" }
    private val preview = JLabel().apply { horizontalAlignment = SwingConstants.CENTER }
    private val detail = JTextArea(4, 20).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private var updating = false
    private var lastItems = emptyList<ShareItem>()
    private var qrIdentity = ""
    private var previewIdentity: String? = null
    private var lastClients = emptyList<String>()
    private var lastTransfers = emptyList<Transfer>()
    private val timer = Timer(300) { refresh() }

    init {
        iconImages = AppIcon.images
        defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        minimumSize = Dimension(820, 650)
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        size = Dimension(minOf(1080, screen.width - 30), minOf(940, screen.height - 30))
        setLocationRelativeTo(null)
        contentPane = JPanel(BorderLayout(16, 16)).apply {
            background = backgroundColor
            border = EmptyBorder(20, 20, 16, 20)
        }
        val title = JLabel("LocalShare", ImageIcon(AppIcon.image(32)), SwingConstants.LEFT).apply {
            font = Font(Font.SANS_SERIF, Font.BOLD, 28); iconTextGap = 12
        }
        contentPane.add(title, BorderLayout.NORTH)

        val left = ViewportColumn().apply {
            add(connectionCard()); add(Box.createVerticalStrut(12)); add(composeCard())
        }
        val leftScroll = JScrollPane(left, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
            minimumSize = Dimension(320, 200); preferredSize = Dimension(480, 600)
            verticalScrollBar.unitIncrement = 18; border = null
        }
        val right = JPanel(BorderLayout(8, 8)).apply {
            border = EmptyBorder(14, 14, 14, 14)
            add(label("Shared history", 20), BorderLayout.NORTH)
            history.selectionMode = ListSelectionModel.SINGLE_SELECTION
            history.cellRenderer = ItemRenderer()
            history.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
            add(JScrollPane(history).apply { preferredSize = Dimension(440, 250) }, BorderLayout.CENTER)
            add(vertical().apply {
                add(detail)
                add(preview)
                add(row(button("Copy text") { history.selectedValue?.takeIf { it.text != null }?.let { item ->
                    controller.task { controller.copy(controller.host.files.store.readText(item)) }
                } }, button("Save as…") { saveSelected() }, button("Delete") {
                    history.selectedValue?.let { item -> controller.task { controller.host.files.store.delete(item.id); controller.activity = "Removed from shared space" } }
                }))
            }, BorderLayout.SOUTH)
        }
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftScroll, right).apply { resizeWeight = 0.48; border = null; dividerSize = 10 }
        contentPane.add(split, BorderLayout.CENTER)
        contentPane.add(bottomPanel(), BorderLayout.SOUTH)
        applyTheme(contentPane)
        startButton.background = accentColor; startButton.foreground = backgroundColor
        rootPane.transferHandler = fileDropHandler()
        (contentPane as JPanel).transferHandler = fileDropHandler()
        history.transferHandler = fileDropHandler()
        controller.onError = { message -> JOptionPane.showMessageDialog(this, message, "LocalShare", JOptionPane.ERROR_MESSAGE) }
        addWindowListener(object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent) { timer.stop(); controller.close() }
        })
        timer.start()
    }

    private fun connectionCard() = vertical().apply {
        border = EmptyBorder(14, 14, 14, 14)
        add(status.apply { font = font.deriveFont(Font.BOLD, 18f) })
        add(Box.createVerticalStrut(10))
        connection.maximumSize = Dimension(Int.MAX_VALUE, 32)
        connection.minimumSize = Dimension(100, 32)
        connection.preferredSize = Dimension(350, 32)
        connection.prototypeDisplayValue = LanAddress("192.168.100.100", "Wi-Fi")
        connection.accessibleContext.accessibleName = "Local network address"
        connection.addActionListener {
            if (!updating) (connection.selectedItem as? LanAddress)?.let { choice -> controller.network { select(choice.address) } }
        }
        add(connection)
        add(Box.createVerticalStrut(8))
        startButton.accessibleContext.accessibleName = "Start or stop local sharing server"
        startButton.addActionListener { if (controller.snapshot.get().requested) controller.network { stop() } else controller.network { start() } }
        add(startButton)
        add(Box.createVerticalStrut(10)); add(address)
        add(row(button("Copy address") { controller.snapshot.get().url?.let(controller::copy) }, button("New code") { controller.network { renewCode() } }))
        add(pairingPanel.apply {
            add(vertical().apply {
                add(Box.createVerticalGlue())
                add(pin.apply { font = Font(Font.MONOSPACED, Font.BOLD, 20) })
                add(expires.apply { font = font.deriveFont(11f) })
                add(Box.createVerticalGlue())
            }, BorderLayout.CENTER)
            add(qr.apply { preferredSize = Dimension(152, 152) }, BorderLayout.EAST)
            maximumSize = Dimension(Int.MAX_VALUE, 158)
        })
        add(label(if (controller.host.transport.scheme == "https") "<html>HTTPS · Client devices must trust your certificate.</html>" else "<html>HTTP is not encrypted. Use a trusted network.</html>", 12))
        components.filterIsInstance<JComponent>().forEach { it.alignmentX = Component.LEFT_ALIGNMENT }
    }

    private fun composeCard() = vertical().apply {
        border = EmptyBorder(14, 14, 14, 14)
        add(label("Share", 20)); add(Box.createVerticalStrut(8))
        textInput.lineWrap = true; textInput.wrapStyleWord = true
        textInput.accessibleContext.accessibleName = "Text or link to share"
        textInput.toolTipText = "Text or link"
        add(JScrollPane(textInput).apply { minimumSize = Dimension(220, 85); preferredSize = Dimension(400, 85) })
        shareButton.addActionListener {
            val text = textInput.text
            controller.addText(text) { if (textInput.text == text) textInput.text = "" }
        }
        add(row(shareButton, button("Add files…") { chooseFiles() }, button("Paste") { controller.paste() }))
        add(label("Drop files here", 12))
        transferHandler = fileDropHandler()
        components.filterIsInstance<JComponent>().forEach { it.alignmentX = Component.LEFT_ALIGNMENT }
    }

    private fun bottomPanel() = vertical().apply {
        val listPanel = JPanel(GridLayout(1, 2, 14, 0))
        listPanel.add(JPanel(BorderLayout(6, 6)).apply {
            add(label("Connected devices", 16), BorderLayout.NORTH)
            clients.cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                    val client = value as Client
                    return super.getListCellRendererComponent(list, "${client.name} · ${client.address}", index, selected, focus)
                }
            }
            add(JScrollPane(clients).apply { preferredSize = Dimension(300, 65) }, BorderLayout.CENTER)
            add(button("Disconnect") { clients.selectedValue?.let { client -> controller.network { revoke(client.id) } } }, BorderLayout.EAST)
        })
        listPanel.add(JPanel(BorderLayout(6, 6)).apply {
            add(label("Transfers", 16), BorderLayout.NORTH)
            transfers.cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                    val transfer = value as Transfer
                    val progress = if (transfer.total > 0) "${(transfer.done * 100 / transfer.total).coerceIn(0, 100)}%" else bytes(transfer.done)
                    val rate = transfer.done * 1000 / (System.currentTimeMillis() - transfer.started).coerceAtLeast(1)
                    val eta = if (rate > 0 && transfer.total >= transfer.done) " · ${(transfer.total - transfer.done) / rate}s left" else ""
                    return super.getListCellRendererComponent(list, "${transfer.name} · $progress · ${bytes(rate)}/s$eta · ${transfer.state}", index, selected, focus)
                }
            }
            add(JPanel(BorderLayout(0, 4)).apply {
                add(JScrollPane(transfers).apply { preferredSize = Dimension(300, 48) }, BorderLayout.CENTER)
                add(transferProgress, BorderLayout.SOUTH)
            }, BorderLayout.CENTER)
            add(button("Cancel") { transfers.selectedValue?.let { transfer -> controller.task { controller.host.files.store.cancel(transfer.id) } } }, BorderLayout.EAST)
        })
        add(listPanel); add(Box.createVerticalStrut(6)); add(quota); add(activity)
    }

    private fun refresh() {
        val state = controller.snapshot.get()
        status.text = state.status
        startButton.text = if (state.requested) "Stop server" else "Start server"
        startButton.isEnabled = state.requested || state.addresses.isNotEmpty()
        if (pairingPanel.isVisible != state.running) { pairingPanel.isVisible = state.running; pairingPanel.parent.revalidate() }
        val displayed = (0 until connection.itemCount).map { connection.getItemAt(it) }
        val choices = state.addresses + if (state.selectedAddress != null && state.addresses.none { it.address == state.selectedAddress }) listOf(LanAddress(state.selectedAddress, "Unavailable")) else emptyList()
        if (displayed != choices || (connection.selectedItem as? LanAddress)?.address != state.selectedAddress) {
            updating = true
            connection.model = DefaultComboBoxModel(choices.toTypedArray())
            connection.selectedItem = choices.firstOrNull { it.address == state.selectedAddress }
            updating = false
        }
        if (address.text != state.url.orEmpty()) address.text = state.url.orEmpty()
        pin.text = if (state.running) "Code ${state.pin}" else " "
        val remaining = ((state.expires - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
        expires.text = if (state.running) "${remaining / 60}:${(remaining % 60).toString().padStart(2, '0')} left · ${state.clients.size}/8 devices" else " "
        val nextQr = if (state.running) "${state.url}/#${state.token}" else ""
        if (nextQr != qrIdentity) {
            qrIdentity = nextQr; qr.icon = null
            if (nextQr.isNotEmpty()) controller.task {
                val image = qrImage(nextQr)
                SwingUtilities.invokeLater { if (qrIdentity == nextQr) qr.icon = ImageIcon(image) }
            }
        }
        if (lastItems != state.items) {
            val selected = history.selectedValue?.id
            historyModel.clear(); state.items.forEach(historyModel::addElement)
            state.items.indexOfFirst { it.id == selected }.takeIf { it >= 0 }?.let { history.selectedIndex = it }
            lastItems = state.items
        }
        val clientIds = state.clients.map { it.id }
        if (clientIds != lastClients) {
            val id = clients.selectedValue?.id
            clientModel.clear(); state.clients.forEach(clientModel::addElement)
            state.clients.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { clients.selectedIndex = it }
            lastClients = clientIds
        }
        if (lastTransfers != state.transfers) {
            val id = transfers.selectedValue?.id
            transferModel.clear(); state.transfers.take(25).forEach(transferModel::addElement)
            state.transfers.take(25).indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { transfers.selectedIndex = it }
            lastTransfers = state.transfers
        }
        val active = transfers.selectedValue?.takeIf { it.state == "transferring" } ?: state.transfers.firstOrNull { it.state == "transferring" }
        transferProgress.isIndeterminate = active != null && active.total < 0
        transferProgress.value = if (active != null && active.total > 0) (active.done * 100 / active.total).coerceIn(0, 100).toInt() else 0
        transferProgress.string = active?.let { "${bytes(it.done)} / ${if (it.total >= 0) bytes(it.total) else "unknown"}" } ?: "No active transfer"
        state.storage?.let { quota.text = "Available ${bytes(it.availableBytes)} · Workspace ${bytes(it.managedBytes)} / ${bytes(it.quotaBytes)}" }
        activity.text = controller.activity ?: " "
    }

    private fun showSelected() {
        val item = history.selectedValue
        val identity = item?.id
        if (identity == previewIdentity) return
        previewIdentity = identity; preview.icon = null
        detail.text = item?.let { "${it.name} · ${bytes(it.size)}\n${it.text?.take(1000) ?: it.mime}" }.orEmpty()
        if (item != null && item.mime in setOf("image/png", "image/jpeg")) controller.task {
            val data = controller.host.files.thumbnail(item)
            val image = data?.let { ImageIO.read(ByteArrayInputStream(it)) }
            SwingUtilities.invokeLater { if (previewIdentity == identity) preview.icon = image?.let {
                val ratio = minOf(180.0 / it.width, 180.0 / it.height, 1.0)
                ImageIcon(it.getScaledInstance((it.width * ratio).toInt().coerceAtLeast(1), (it.height * ratio).toInt().coerceAtLeast(1), Image.SCALE_SMOOTH))
            } }
        }
    }

    private fun saveSelected() {
        val item = history.selectedValue ?: return
        val chooser = JFileChooser().apply { selectedFile = java.io.File(item.name) }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val destination = chooser.selectedFile.toPath()
        // Existence checks/validation happen off EDT before the explicit replacement decision.
        controller.task {
            controller.host.files.validateExport(item, destination)
            val exists = Files.exists(destination)
            if (exists) SwingUtilities.invokeLater {
                if (JOptionPane.showConfirmDialog(this, "Replace ${destination.fileName}?", "Save file", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION)
                    controller.task { controller.host.files.save(item, destination, true); controller.activity = "File saved" }
            } else { controller.host.files.save(item, destination, false); controller.activity = "File saved" }
        }
    }

    private fun chooseFiles() {
        val chooser = JFileChooser().apply { isMultiSelectionEnabled = true; fileSelectionMode = JFileChooser.FILES_ONLY }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) controller.importFiles(chooser.selectedFiles.map { it.toPath() })
    }
    private fun fileDropHandler() = object : TransferHandler() {
        override fun canImport(support: TransferSupport) = support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
        override fun importData(support: TransferSupport): Boolean {
            if (!canImport(support)) return false
            return try {
                @Suppress("UNCHECKED_CAST") val files = support.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<java.io.File>
                controller.importFiles(files.map { it.toPath() }); true
            } catch (_: Exception) { false }
        }
    }
    private fun applyTheme(component: Component) {
        component.foreground = foregroundColor
        component.background = if (component === contentPane) backgroundColor else cardColor
        component.font = if (component is JLabel) component.font else Font(Font.SANS_SERIF, Font.PLAIN, 14)
        if (component is JList<*>) { component.selectionBackground = Color(62, 94, 72); component.selectionForeground = foregroundColor; component.fixedCellHeight = 38 }
        if (component is JTextArea || component is JTextField) component.background = Color(19, 38, 27)
        if (component is JTextArea) component.caretColor = foregroundColor
        if (component is Container) component.components.forEach(::applyTheme)
    }
    private fun label(text: String, size: Int) = JLabel(text).apply { font = Font(Font.SANS_SERIF, if (size >= 16) Font.BOLD else Font.PLAIN, size) }
    private fun vertical() = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); alignmentX = Component.LEFT_ALIGNMENT }
    private fun row(vararg components: Component) = JPanel(FlowLayout(FlowLayout.LEFT, 6, 6)).apply { components.forEach(::add) }
    private fun button(text: String, action: () -> Unit) = JButton(text).apply { addActionListener { action() } }
    private inner class ItemRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
            val item = value as ShareItem
            val title = item.text?.replace('\n', ' ')?.take(70) ?: item.name
            return super.getListCellRendererComponent(list, "$title  ·  ${bytes(item.size)}", index, selected, focus)
        }
    }
}

private class ViewportColumn : JPanel(), Scrollable {
    init { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = 18
    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = (visibleRect.height - 30).coerceAtLeast(18)
}

fun bytes(value: Long): String {
    if (value < 1024) return "$value B"
    val units = arrayOf("KiB", "MiB", "GiB", "TiB")
    var amount = value.toDouble() / 1024; var index = 0
    while (amount >= 1024 && index < units.lastIndex) { amount /= 1024; index++ }
    return "%.1f %s".format(amount, units[index])
}

fun qrImage(value: String): BufferedImage {
    val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 152, 152)
    return BufferedImage(matrix.width, matrix.height, BufferedImage.TYPE_INT_RGB).apply {
        for (y in 0 until height) for (x in 0 until width) setRGB(x, y, if (matrix[x, y]) Color.BLACK.rgb else Color.WHITE.rgb)
    }
}
