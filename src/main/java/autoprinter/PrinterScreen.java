package autoprinter;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

public class PrinterScreen extends Screen {
    private final AutoPrinter bot;
    private TextFieldWidget each, total;

    PrinterScreen(AutoPrinter bot) { super(Text.literal("AutoPrinter")); this.bot = bot; }

    @Override
    protected void init() {
        int x = width / 2 - 100, y = height / 2 - 70;
        each = field(x, y, bot.maxEach);
        total = field(x, y + 36, bot.budget);
        addDrawableChild(ButtonWidget.builder(label(), b -> { bot.autoConfirm = !bot.autoConfirm; b.setMessage(label()); })
            .dimensions(x, y + 66, 200, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Start"), b -> { save(); close(); bot.start(client); })
            .dimensions(x, y + 92, 98, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Stop"), b -> { bot.stop(client, "Stopped"); close(); })
            .dimensions(x + 102, y + 92, 98, 20).build());
    }

    private Text label() { return Text.literal("Auto-click confirm: " + (bot.autoConfirm ? "ON" : "OFF")); }

    private TextFieldWidget field(int x, int y, long value) {
        var f = new TextFieldWidget(textRenderer, x, y, 200, 18, Text.empty());
        f.setTextPredicate(s -> s.matches("\\d{0,12}"));
        f.setText(Long.toString(value));
        return addDrawableChild(f);
    }

    private void save() {
        bot.maxEach = parse(each);
        long b = parse(total);
        if (b != bot.budget) { bot.budget = b; bot.spent = 0; }
    }

    private long parse(TextFieldWidget f) { return f.getText().isEmpty() ? 0 : Long.parseLong(f.getText()); }

    @Override
    public void close() { save(); super.close(); }

    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        super.render(ctx, mx, my, delta);
        int x = width / 2 - 100, y = height / 2 - 70;
        ctx.drawTextWithShadow(textRenderer, "Max price per item ($)", x, y - 11, 0xFFFFFFFF);
        ctx.drawTextWithShadow(textRenderer, "Total budget ($), spent: " + bot.spent, x, y + 25, 0xFFFFFFFF);
    }
}
