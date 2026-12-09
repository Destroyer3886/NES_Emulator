import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseMotionAdapter;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

//Debug window: renders all four nametables as the PPU currently sees them (including its hardcoded
//vertical-mirroring VRAM wraparound) into one 512x480 image, with tile info on hover or click.
public class NametableViewerDialog extends JDialog {

    private static final int NT_SCALE = 2; //on-screen pixels per PPU pixel

    private final PPU ppu;

    private final BufferedImage image;
    private final int[] pixels;

    private JCheckBox hoverModeCheckbox;
    private JLabel tileImageLabel;
    private JLabel tileIdValue, ntAddressValue, coordsValue, paletteValue, attrAddressValue, attrQuadrantValue;

    //Currently inspected tile, or -1 if nothing selected yet
    private int selNt = -1, selTileX = -1, selTileY = -1;

    public NametableViewerDialog(Frame owner, PPU ppu) {
        super(owner, "Nametable Viewer", false);
        this.ppu = ppu;

        image = new BufferedImage(512, 480, BufferedImage.TYPE_INT_RGB);
        pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();

        setLayout(new BorderLayout(8, 8));

        NTImagePanel imagePanel = new NTImagePanel();
        imagePanel.setPreferredSize(new Dimension(512 * NT_SCALE, 480 * NT_SCALE));
        JScrollPane scrollPane = new JScrollPane(imagePanel);
        add(scrollPane, BorderLayout.CENTER);

        add(buildSidePanel(), BorderLayout.EAST);

        setSize(1150, 760);
        setLocationRelativeTo(owner);

        buildImage();
    }

    private JPanel buildSidePanel() {
        JPanel side = new JPanel();
        side.setLayout(new BoxLayout(side, BoxLayout.Y_AXIS));
        side.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        side.setPreferredSize(new Dimension(260, 0));

        hoverModeCheckbox = new JCheckBox("Hover / Click", true);
        hoverModeCheckbox.setAlignmentX(Component.LEFT_ALIGNMENT);
        hoverModeCheckbox.setToolTipText("Checked: info updates on hover. Unchecked: info only updates when you click a tile.");
        side.add(hoverModeCheckbox);
        side.add(Box.createVerticalStrut(10));

        tileImageLabel = new JLabel();
        tileImageLabel.setPreferredSize(new Dimension(128, 128));
        tileImageLabel.setMaximumSize(new Dimension(128, 128));
        tileImageLabel.setBorder(BorderFactory.createLineBorder(Color.GRAY));
        tileImageLabel.setHorizontalAlignment(SwingConstants.CENTER);
        tileImageLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        tileImageLabel.setOpaque(true);
        tileImageLabel.setBackground(Color.DARK_GRAY);
        side.add(tileImageLabel);
        side.add(Box.createVerticalStrut(14));

        tileIdValue = addInfoRow(side, "Tile ID:");
        ntAddressValue = addInfoRow(side, "Nametable Address:");
        coordsValue = addInfoRow(side, "X, Y:");
        paletteValue = addInfoRow(side, "Palette:");
        attrAddressValue = addInfoRow(side, "Attribute Address:");
        attrQuadrantValue = addInfoRow(side, "Attribute Quadrant:");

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

    //Rebuilds the 4-nametable image from current PPU state, reading each tile/attribute byte and
    //pattern row once rather than re-reading PPU memory per output pixel.
    public void refresh() {
        buildImage();
        repaint();
    }

    private void buildImage() {
        int bgTableOffset = ((ppu.ppuctrl & 0x10) != 0) ? 0x1000 : 0x0000;

        int backdrop = PPU.NES_PALETTE[ppu.debugPpuRead(0x3F00) & 0x3F];
        int[][] bgPalette = new int[4][4];
        for (int g = 0; g < 4; g++) {
            bgPalette[g][0] = backdrop;
            for (int v = 1; v < 4; v++) {
                bgPalette[g][v] = PPU.NES_PALETTE[ppu.debugPpuRead(0x3F00 + g * 4 + v) & 0x3F];
            }
        }

        for (int nt = 0; nt < 4; nt++) {
            int ntBase = 0x2000 + nt * 0x400;
            int originX = (nt % 2) * 256;
            int originY = (nt / 2) * 240;

            for (int tileY = 0; tileY < 30; tileY++) {
                for (int tileX = 0; tileX < 32; tileX++) {
                    int tileId = ppu.debugPpuRead(ntBase + tileY * 32 + tileX) & 0xFF;
                    int attrByte = ppu.debugPpuRead(ntBase + 0x3C0 + (tileY / 4) * 8 + (tileX / 4)) & 0xFF;
                    int shift = ((tileY % 4) / 2) * 4 + ((tileX % 4) / 2) * 2;
                    int group = (attrByte >> shift) & 0x03;
                    int tileOffset = bgTableOffset + tileId * 16;

                    for (int py = 0; py < 8; py++) {
                        int plane0 = ppu.debugPpuRead(tileOffset + py) & 0xFF;
                        int plane1 = ppu.debugPpuRead(tileOffset + py + 8) & 0xFF;
                        int destY = originY + tileY * 8 + py;
                        int rowBase = destY * 512 + originX + tileX * 8;
                        for (int px = 0; px < 8; px++) {
                            int bit0 = (plane0 >> (7 - px)) & 1;
                            int bit1 = (plane1 >> (7 - px)) & 1;
                            int val = (bit1 << 1) | bit0;
                            pixels[rowBase + px] = bgPalette[group][val];
                        }
                    }
                }
            }
        }
    }

    //Translates a mouse position (in NT_SCALE-scaled image-panel pixels) into tile
    //coordinates and updates the side panel.
    private void inspectAt(int px, int py) {
        int ix = px / NT_SCALE;
        int iy = py / NT_SCALE;
        if (ix < 0 || ix >= 512 || iy < 0 || iy >= 480) return;

        int nt = (iy / 240) * 2 + (ix / 256);
        int tileX = (ix % 256) / 8;
        int tileY = (iy % 240) / 8;

        selNt = nt;
        selTileX = tileX;
        selTileY = tileY;
        updateInfoPanel();
    }

    private void updateInfoPanel() {
        if (selNt < 0) return;

        int ntBase = 0x2000 + selNt * 0x400;
        int tileAddr = ntBase + selTileY * 32 + selTileX;
        int tileId = ppu.debugPpuRead(tileAddr) & 0xFF;

        int attrX = selTileX / 4, attrY = selTileY / 4;
        int attrAddr = ntBase + 0x3C0 + attrY * 8 + attrX;
        int attrByte = ppu.debugPpuRead(attrAddr) & 0xFF;
        int shift = ((selTileY % 4) / 2) * 4 + ((selTileX % 4) / 2) * 2;
        int group = (attrByte >> shift) & 0x03;

        boolean top = (selTileY % 4) / 2 == 0;
        boolean left = (selTileX % 4) / 2 == 0;
        String quadrant = (top ? "T" : "B") + (left ? "L" : "R");

        tileIdValue.setText(String.format("0x%02X (%d)", tileId, tileId));
        ntAddressValue.setText(String.format("$%04X (NT%d)", tileAddr, selNt));
        coordsValue.setText(selTileX + ", " + selTileY);
        paletteValue.setText("Palette " + group);
        attrAddressValue.setText(String.format("$%04X", attrAddr));
        attrQuadrantValue.setText(quadrant);

        //Magnified tile preview, pulled straight from the already-rendered image.
        int originX = (selNt % 2) * 256 + selTileX * 8;
        int originY = (selNt / 2) * 240 + selTileY * 8;
        BufferedImage tileImg = image.getSubimage(originX, originY, 8, 8);
        Image scaled = tileImg.getScaledInstance(128, 128, Image.SCALE_REPLICATE);
        tileImageLabel.setIcon(new ImageIcon(scaled));
    }

    private class NTImagePanel extends JPanel {
        NTImagePanel() {
            addMouseMotionListener(new MouseMotionAdapter() {
                @Override
                public void mouseMoved(MouseEvent e) {
                    if (hoverModeCheckbox.isSelected()) {
                        inspectAt(e.getX(), e.getY());
                    }
                }
            });
            addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    inspectAt(e.getX(), e.getY());
                }
            });
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            g.drawImage(image, 0, 0, 512 * NT_SCALE, 480 * NT_SCALE, null);

            if (selNt >= 0) {
                g.setColor(Color.RED);
                int hx = ((selNt % 2) * 256 + selTileX * 8) * NT_SCALE;
                int hy = ((selNt / 2) * 240 + selTileY * 8) * NT_SCALE;
                g.drawRect(hx, hy, 8 * NT_SCALE - 1, 8 * NT_SCALE - 1);
            }

            //Nametable quadrant separators
            g.setColor(Color.YELLOW);
            g.drawLine(256 * NT_SCALE, 0, 256 * NT_SCALE, 480 * NT_SCALE);
            g.drawLine(0, 240 * NT_SCALE, 512 * NT_SCALE, 240 * NT_SCALE);
        }
    }
}
