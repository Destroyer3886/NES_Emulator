import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseMotionAdapter;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

//Debug window: shows every CHR tile in both pattern tables (fixed grayscale ramp, since a raw tile has
//no palette) plus the 8 loaded palettes as swatches, with an info panel updated on hover or click.
public class PPUInspectorDialog extends JDialog {

    private static final int TILE_SCALE = 4; //on-screen pixels per CHR pixel (128 -> 512)
    private static final int TABLE_PX = 128 * TILE_SCALE;
    private static final int SWATCH = 32;

    //Fixed grayscale ramp used only for the raw CHR display (0..3 -> shade)
    private static final int[] GRAY_RAMP = {0x000000, 0x555555, 0xAAAAAA, 0xFFFFFF};

    private final PPU ppu;

    private final BufferedImage[] tableImages = new BufferedImage[2];
    private final int[][] tablePixels = new int[2][];

    private JCheckBox hoverModeCheckbox;
    private JLabel tileImageLabel;
    private JLabel tileAddrValue, tileIdValue, tileBsValue;
    private JLabel colorIdValue, colorAddrValue, colorPaletteValue;
    private JPanel[] bgSwatches = new JPanel[16];
    private JPanel[] spriteSwatches = new JPanel[16];

    //Currently selected CHR tile: which pattern table (0/1) and tile index (0-255)
    private int selTable = -1, selTileIndex = -1;

    public PPUInspectorDialog(Frame owner, PPU ppu) {
        super(owner, "PPU Inspector", false);
        this.ppu = ppu;

        for (int t = 0; t < 2; t++) {
            tableImages[t] = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
            tablePixels[t] = ((DataBufferInt) tableImages[t].getRaster().getDataBuffer()).getData();
        }

        setLayout(new BorderLayout(8, 8));

        JPanel center = new JPanel();
        center.setLayout(new BoxLayout(center, BoxLayout.Y_AXIS));

        JPanel tablesRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 16, 8));
        tablesRow.add(wrapWithLabel(new PatternTablePanel(0), "Pattern Table 0 ($0000-$0FFF)"));
        tablesRow.add(wrapWithLabel(new PatternTablePanel(1), "Pattern Table 1 ($1000-$1FFF)"));
        center.add(tablesRow);

        center.add(buildPaletteRow("Background Palettes", bgSwatches, 0x3F00));
        center.add(buildPaletteRow("Sprite Palettes", spriteSwatches, 0x3F10));

        add(new JScrollPane(center), BorderLayout.CENTER);
        add(buildSidePanel(), BorderLayout.EAST);

        setSize(1250, 800);
        setLocationRelativeTo(owner);

        refresh();
    }

    private JPanel wrapWithLabel(JComponent comp, String title) {
        JPanel p = new JPanel(new BorderLayout());
        p.add(new JLabel(title, SwingConstants.CENTER), BorderLayout.NORTH);
        comp.setPreferredSize(new Dimension(TABLE_PX, TABLE_PX));
        p.add(comp, BorderLayout.CENTER);
        return p;
    }

    private JPanel buildPaletteRow(String title, JPanel[] swatchArray, int baseAddr) {
        JPanel outer = new JPanel(new BorderLayout());
        outer.add(new JLabel(title), BorderLayout.NORTH);

        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 4));
        for (int p = 0; p < 4; p++) {
            for (int c = 0; c < 4; c++) {
                int idx = p * 4 + c;
                JPanel swatch = new JPanel();
                swatch.setPreferredSize(new Dimension(SWATCH, SWATCH));
                swatch.setBorder(BorderFactory.createLineBorder(Color.BLACK));
                final int paletteAddr = baseAddr + p * 4 + c;
                final int paletteNum = p;
                swatch.addMouseListener(new MouseAdapter() {
                    @Override
                    public void mouseEntered(MouseEvent e) {
                        if (hoverModeCheckbox.isSelected()) inspectColor(paletteAddr, paletteNum, baseAddr == 0x3F10);
                    }
                    @Override
                    public void mouseClicked(MouseEvent e) {
                        inspectColor(paletteAddr, paletteNum, baseAddr == 0x3F10);
                    }
                });
                swatchArray[idx] = swatch;
                row.add(swatch);
            }
            if (p < 3) row.add(Box.createHorizontalStrut(10));
        }
        outer.add(row, BorderLayout.CENTER);
        return outer;
    }

    private JPanel buildSidePanel() {
        JPanel side = new JPanel();
        side.setLayout(new BoxLayout(side, BoxLayout.Y_AXIS));
        side.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        side.setPreferredSize(new Dimension(260, 0));

        hoverModeCheckbox = new JCheckBox("Hover / Click", true);
        hoverModeCheckbox.setAlignmentX(Component.LEFT_ALIGNMENT);
        hoverModeCheckbox.setToolTipText("Checked: info updates on hover. Unchecked: info only updates when you click.");
        side.add(hoverModeCheckbox);
        side.add(Box.createVerticalStrut(12));

        JLabel tileHeader = new JLabel("CHR Tile");
        tileHeader.setFont(tileHeader.getFont().deriveFont(Font.BOLD, 14f));
        tileHeader.setAlignmentX(Component.LEFT_ALIGNMENT);
        side.add(tileHeader);
        side.add(Box.createVerticalStrut(6));

        tileImageLabel = new JLabel();
        tileImageLabel.setPreferredSize(new Dimension(128, 128));
        tileImageLabel.setMaximumSize(new Dimension(128, 128));
        tileImageLabel.setBorder(BorderFactory.createLineBorder(Color.GRAY));
        tileImageLabel.setHorizontalAlignment(SwingConstants.CENTER);
        tileImageLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        tileImageLabel.setOpaque(true);
        tileImageLabel.setBackground(Color.DARK_GRAY);
        side.add(tileImageLabel);
        side.add(Box.createVerticalStrut(10));

        tileAddrValue = addInfoRow(side, "Address:");
        tileIdValue = addInfoRow(side, "Tile ID:");
        tileBsValue = addInfoRow(side, "Background / Sprite:");

        side.add(Box.createVerticalStrut(16));
        JLabel colorHeader = new JLabel("Palette Color");
        colorHeader.setFont(colorHeader.getFont().deriveFont(Font.BOLD, 14f));
        colorHeader.setAlignmentX(Component.LEFT_ALIGNMENT);
        side.add(colorHeader);
        side.add(Box.createVerticalStrut(6));

        colorIdValue = addInfoRow(side, "Color ID:");
        colorAddrValue = addInfoRow(side, "Address:");
        colorPaletteValue = addInfoRow(side, "Palette:");

        side.add(Box.createVerticalGlue());
        return side;
    }

    private JLabel addInfoRow(JPanel parent, String labelText) {
        JLabel title = new JLabel(labelText);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        title.setFont(title.getFont().deriveFont(Font.BOLD));
        JLabel value = new JLabel("-");
        value.setAlignmentX(Component.LEFT_ALIGNMENT);
        parent.add(title);
        parent.add(value);
        parent.add(Box.createVerticalStrut(8));
        return value;
    }

    //Rebuilds both pattern-table images and refreshes the palette swatch colors from
    //current PPU state, then repaints everything.
    public void refresh() {
        buildTableImage(0);
        buildTableImage(1);
        refreshSwatches(bgSwatches, 0x3F00);
        refreshSwatches(spriteSwatches, 0x3F10);
        repaint();
    }

    private void buildTableImage(int table) {
        int base = table * 0x1000;
        int[] px = tablePixels[table];
        for (int tileIndex = 0; tileIndex < 256; tileIndex++) {
            int tileOffset = base + tileIndex * 16;
            int originX = (tileIndex % 16) * 8;
            int originY = (tileIndex / 16) * 8;
            for (int py = 0; py < 8; py++) {
                int plane0 = ppu.debugPpuRead(tileOffset + py) & 0xFF;
                int plane1 = ppu.debugPpuRead(tileOffset + py + 8) & 0xFF;
                int rowBase = (originY + py) * 128 + originX;
                for (int p = 0; p < 8; p++) {
                    int bit0 = (plane0 >> (7 - p)) & 1;
                    int bit1 = (plane1 >> (7 - p)) & 1;
                    int val = (bit1 << 1) | bit0;
                    px[rowBase + p] = GRAY_RAMP[val];
                }
            }
        }
    }

    private void refreshSwatches(JPanel[] swatches, int baseAddr) {
        for (int p = 0; p < 4; p++) {
            for (int c = 0; c < 4; c++) {
                int idx = p * 4 + c;
                int sysColor = ppu.debugPpuRead(baseAddr + p * 4 + c) & 0x3F;
                swatches[idx].setBackground(new Color(PPU.NES_PALETTE[sysColor]));
            }
        }
    }

    private void inspectColor(int address, int paletteNum, boolean sprite) {
        int sysColor = ppu.debugPpuRead(address) & 0x3F;
        colorIdValue.setText(String.format("0x%02X (%d)", sysColor, sysColor));
        colorAddrValue.setText(String.format("$%04X", address));
        colorPaletteValue.setText((sprite ? "Sprite " : "Background ") + paletteNum);
    }

    private void inspectTile(int table, int tileIndex) {
        selTable = table;
        selTileIndex = tileIndex;

        int address = table * 0x1000 + tileIndex * 16;
        tileAddrValue.setText(String.format("$%04X", address));
        tileIdValue.setText(String.format("0x%02X (%d)", tileIndex, tileIndex));

        boolean bgTable = table == ((ppu.ppuctrl & 0x10) != 0 ? 1 : 0);
        boolean spriteTable = table == ((ppu.ppuctrl & 0x08) != 0 ? 1 : 0);
        String bs;
        if (bgTable && spriteTable) bs = "B / S";
        else if (bgTable) bs = "B";
        else if (spriteTable) bs = "S";
        else bs = "-";
        tileBsValue.setText(bs);

        int originX = (tileIndex % 16) * 8;
        int originY = (tileIndex / 16) * 8;
        BufferedImage tileImg = tableImages[table].getSubimage(originX, originY, 8, 8);
        Image scaled = tileImg.getScaledInstance(128, 128, Image.SCALE_REPLICATE);
        tileImageLabel.setIcon(new ImageIcon(scaled));
    }

    private class PatternTablePanel extends JPanel {
        private final int table;

        PatternTablePanel(int table) {
            this.table = table;
            addMouseMotionListener(new MouseMotionAdapter() {
                @Override
                public void mouseMoved(MouseEvent e) {
                    if (hoverModeCheckbox.isSelected()) inspectAt(e.getX(), e.getY());
                }
            });
            addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    inspectAt(e.getX(), e.getY());
                }
            });
        }

        private void inspectAt(int px, int py) {
            int ix = px / TILE_SCALE;
            int iy = py / TILE_SCALE;
            if (ix < 0 || ix >= 128 || iy < 0 || iy >= 128) return;
            int tileX = ix / 8, tileY = iy / 8;
            inspectTile(table, tileY * 16 + tileX);
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            g.drawImage(tableImages[table], 0, 0, TABLE_PX, TABLE_PX, null);
            if (selTable == table) {
                g.setColor(Color.RED);
                int hx = (selTileIndex % 16) * 8 * TILE_SCALE;
                int hy = (selTileIndex / 16) * 8 * TILE_SCALE;
                g.drawRect(hx, hy, 8 * TILE_SCALE - 1, 8 * TILE_SCALE - 1);
            }
        }
    }
}
