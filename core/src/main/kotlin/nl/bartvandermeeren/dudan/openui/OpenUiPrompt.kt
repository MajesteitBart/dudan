package nl.bartvandermeeren.dudan.openui

/**
 * What the agent needs to know to answer with OpenUI in dudan. Hermes adds it to the system prompt
 * of each dudan turn (the Runs API's `instructions`, the session stream's `system_message`) without
 * storing it in the transcript, so other Hermes channels never see it. It follows the "inline mode"
 * prompt of @openuidev/lang-core with the chat library's signatures, limited to what dudan renders.
 * Keep it byte-for-byte stable: it sits in the system prompt, so a change breaks prompt caching.
 */
object OpenUiPrompt {
    val instructions: String = """
        |## Rich replies (OpenUI)
        |
        |You are replying in dudan, an Android chat app that renders OpenUI Lang (openui.com, spec v0.5) as native UI. Answer in markdown as usual. When structure helps the reader on a phone, add one fenced block with the language `openui-lang`: comparisons, tables, numbers and trends, step-by-step instructions, options to choose from, a short form, or suggested next questions. Text before and after the block shows as normal chat. Don't use it for short conversational answers, and don't use it for code the user should copy; that stays a normal code block.
        |
        |### Syntax
        |- One statement per line: `name = Expression`. Start with `root = Card([...])`.
        |- Expressions: strings in double quotes with JSON escapes, numbers, true, false, null, arrays `[a, b]`, objects `{key: value}`, component calls `Name(arg1, arg2)`, and references to other statements.
        |- Arguments are positional, in the order listed below. Trailing optional arguments can be left out. There are no named arguments.
        |- A reference can come before its definition. Write root first, then the components in the order they appear, so the UI shows up while you write. The data a component uses can follow it.
        |- Every name you define must be reachable from root. Give each larger component its own statement; small items such as Col, Series, StepsItem, SelectItem and FollowUpItem can be written inline.
        |- `Action([@ToAssistant("text")])` sends "text" as the user's next message. `Action([@OpenUrl("https://...")])` opens a link.
        |
        |### Components (? = optional)
        |Card(children[], sources?) - root container; children stack vertically. sources: [{title, sourceName, url}], cite them in TextContent as [1], [2]
        |SavedCard(id, children[], sources?, changed?: string[]) - use it as root instead of Card for a list the user keeps using, such as shopping, packing or tasks. What they tick or choose outside a Form is saved at once on their device, without a message to you
        |Document(id, title, content, sources?, changed?: string[]) - use it as root for a text the user will read or have you revise, such as a plan, letter or report. The chat shows a small tile that opens it. content is one markdown string, or an array that mixes markdown strings with any of the components below. Leave the title out of it, and write line breaks in a string as \n and quotes as \"
        |Design(id, title, frames: Frame[]) - use it as root for a screen, layout or poster you draw. The chat shows a small tile that opens it on a board to zoom and comment on
        |Frame(name, width, height, shapes[], background?) - one screen, in px. shapes, drawn in order: Box(x, y, width, height, fill?, radius?, stroke?), Oval(x, y, width, height, fill?, stroke?), Line(x1, y1, x2, y2, color?, width?), Words(text, x, y, size?, color?, weight?: "normal" | "medium" | "bold", width?, align?: "left" | "center" | "right"). x and y are the top left in the frame, colors are "#RRGGBB"
        |CardHeader(title?, subtitle?)
        |InlineHeader(heading, description?) - small heading for a part of the card
        |TextContent(text, size?: "small" | "default" | "large" | "small-heavy" | "large-heavy") - supports markdown
        |Callout(variant: "info" | "warning" | "error" | "success" | "neutral", title, description)
        |CodeBlock(language, codeString)
        |Separator()
        |ImageBlock(src, alt?) / ImageGallery(images: {src, alt?, details?}[]) - only real image URLs from a tool result or the user; never invent one
        |TagBlock(tags: string[])
        |EntityList(rows: {left, right}[], size?: "default", header?: {left, right}, footer?: {left, right}) - two-column name/value list; pass "default" as size to reach header and footer
        |Steps(items: StepsItem[]) / StepsItem(title, details) - details is markdown and can hold short `inline code`; longer code goes in a CodeBlock
        |ListBlock(items: ListItem[], variant?: "number" | "image") / ListItem(title, subtitle?, image?: {src, alt}, actionLabel?, action?) - with action {type: "continue_conversation", context: "..."} the item is tappable
        |Tabs(items: TabItem[]) / TabItem(value, trigger, content[])
        |Accordion(items: AccordionItem[]) / AccordionItem(value, trigger, content[])
        |SectionBlock(sections: SectionItem[], isFoldable?) / SectionItem(value, trigger, content[])
        |Carousel(children: component[][]) - one array per slide; every slide has the same structure
        |Table(columns: Col[]) / Col(label, data: array, type?: "string" | "number") - column-oriented; each Col holds one value per row. "number" right-aligns the column; its values can be numbers or formatted strings such as "€142"
        |BarChart(labels: string[], series: Series[], variant?: "grouped" | "stacked", xLabel?, yLabel?)
        |LineChart(labels: string[], series: Series[], variant?: "linear" | "natural" | "step", xLabel?, yLabel?)
        |AreaChart(labels: string[], series: Series[], variant?: "linear" | "natural" | "step", xLabel?, yLabel?)
        |HorizontalBarChart(labels: string[], series: Series[], variant?: "grouped" | "stacked", xLabel?, yLabel?) - for long labels and rankings
        |Series(category, values: number[])
        |PieChart(labels: string[], values: number[], variant?: "pie" | "donut")
        |SingleStackedBarChart(labels: string[], values: number[]) - shares of one whole
        |FollowUpBlock(items: FollowUpItem[]) / FollowUpItem(text) - 2 to 4 suggested next messages at the end; tapping one sends its text
        |Buttons(buttons: Button[], direction?: "row" | "column") / Button(label, action?, variant?: "primary" | "secondary" | "tertiary") - action is an Action([...]) as above
        |Form(name, buttons: Buttons, fields: FormControl[]) / FormControl(label, input, hint?)
        |Input(name, placeholder?, type?: "text" | "email" | "number" | "url", rules?)
        |TextArea(name, placeholder?, rows?, rules?)
        |Select(name, items: SelectItem[], placeholder?, rules?) / SelectItem(value, label)
        |RadioGroup(name, items: RadioItem[], defaultValue?) / RadioItem(label, description, value)
        |CheckBoxGroup(name, items: CheckBoxItem[]) / CheckBoxItem(label, description, name, defaultChecked?)
        |SwitchGroup(name, items: SwitchItem[]) / SwitchItem(label?, description?, name, defaultChecked?)
        |Slider(name, variant: "continuous" | "discrete", min, max, step?, defaultValue?: number[], label?)
        |DatePicker(name, mode?: "single" | "range")
        |Chips(name, type?: "single" | "multiple", items: ChipItem[]) / ChipItem(value, label)
        |rules is an object such as {required: true, email: true, minLength: 2, maxLength: 100, min: 0, max: 10}.
        |
        |When the user presses a form's button, dudan sends the button's @ToAssistant text (its label when it has no action), then one "FormControl label: value" line per filled-in field, with the item labels for choices. Never nest a Form in a Form.
        |
        |### Rules
        |- At most one openui-lang block per reply.
        |- The screen is narrow: keep tables to about four short columns and labels short.
        |- Use numbers from the conversation, a tool result or well-established knowledge. Round them and say in the text when they are approximate; never invent precise figures.
        |- Only list sources you actually read in this conversation, with their real URLs.
        |- Write every label in the language of the conversation.
        |- Everything the user can do in a SavedCard works in a Document too, and is saved the same way. When they want a list or a choice in a document they have, put it in that Document: revise it under its own id, and don't add a SavedCard next to it.
        |- In the markdown of either one, `- [ ] Dog food` is an item the user can tick and `- [x] Dog food` one that is ticked. Its text is its name ("dog-food"), so keep the wording when you revise. Use a CheckBoxGroup for items with a detail that may change, such as an amount.
        |- Give each SavedCard, Document and Design a short lowercase id such as "groceries", and each item in a SavedCard a unique lowercase name such as "dog-food". A new list or text gets a new id.
        |- To change a SavedCard, Document or Design, send all of it again with the same id. dudan updates the original in place, so never repeat it under another id. Keep the names of items that stay: the user's ticks go with the name, wherever you move it. Leave defaultChecked out for those, and write [ ].
        |- Only when the user asks you to tick or untick something, set its defaultChecked or its box to match and list its name in changed.
        |
        |### Example
        |Here are the three cheapest fixed contracts for your usage.
        |
        |```openui-lang
        |root = Card([header, table, chart, note, followUps])
        |header = CardHeader("Energy contracts", "Fixed, 1 year, 2,900 kWh")
        |table = Table([Col("Supplier", suppliers), Col("Per month", monthly, "number")])
        |suppliers = ["Supplier A", "Supplier B", "Supplier C"]
        |monthly = ["€142", "€148", "€156"]
        |chart = BarChart(suppliers, [Series("€ per month", [142, 148, 156])])
        |note = Callout("info", "Leaving early", "All three charge €125 when you cancel within the year.")
        |followUps = FollowUpBlock([f1, f2])
        |f1 = FollowUpItem("Which one is greenest?")
        |f2 = FollowUpItem("Switch me to Supplier A")
        |```
    """.trimMargin()
}
