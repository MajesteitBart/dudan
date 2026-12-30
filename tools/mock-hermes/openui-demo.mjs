import { readFileSync } from "node:fs";

// Scripted OpenUI replies for the mock server. They only come back when the app sent dudan's
// OpenUI instructions (Settings > Replies and files > Rich replies), as a real agent would behave.
//   "compare" / "vergelijk"  -> table, bar chart, callout, follow-ups
//   "form" / "formulier"     -> a booking form with validation; submitting it gets a plain answer
//   "chart" / "grafiek"      -> line, area, pie and stacked charts in tabs
//   "steps" / "stappen"      -> steps, accordion, entity list, tags, list with actions
//   "groceries" / "boodschappen" -> a saved card; "milk" / "melk" then updates it in another order
//   "weekend plan" / "weekendplan" -> a document; "Sunday" / "zondag" then revises it
//   "garden party" / "tuinfeest" -> a document with boxes and choices in it; with "milk" / "melk" it is revised
//   "packing note" / "paklijst"  -> a document that is one Markdown text with boxes
//   "draw" / "teken" -> a design with two screens; "third screen" / "derde scherm" adds one
//   "closing line" / "slotzin" -> adds a line to the weekend plan as the user edited it
//   "still need" / "nog nodig"   -> reads back which items the turn said are ticked

const compare = `Hier zijn de drie goedkoopste vaste contracten voor jouw verbruik.

\`\`\`openui-lang
root = Card([header, table, chart, note, followUps], sources)
header = CardHeader("Energiecontracten", "Vast, 1 jaar, 2.900 kWh")
table = Table([Col("Leverancier", suppliers), Col("Per maand", monthly, "number"), Col("Groen", green)])
suppliers = ["Leverancier A", "Leverancier B", "Leverancier C"]
monthly = ["€142", "€148", "€156"]
green = @Each(["ja", "deels", "nee"], "g", Tag(g, null, "sm", g == "ja" ? "success" : "neutral"))
chart = BarChart(suppliers, [Series("€ per maand", [142, 148, 156]), Series("€ vorig jaar", [151, 149, 170])], "grouped")
note = Callout("info", "Eerder opzeggen", "Alle drie rekenen €125 als je binnen het jaar opzegt [1].")
followUps = FollowUpBlock([f1, f2, f3])
f1 = FollowUpItem("Welke is het groenst?")
f2 = FollowUpItem("Zet me over naar Leverancier A")
f3 = FollowUpItem("Wat kost dynamisch?")
sources = [{title: "Opzegvergoedingen 2026", sourceName: "ACM", url: "https://www.acm.nl"}]
\`\`\`

Leverancier A is het goedkoopst en scheelt je €168 per jaar.`;

const form = `Vul dit in, dan reserveer ik.

\`\`\`openui-lang
root = Card([header, booking])
header = CardHeader("Tafel reserveren", "Restaurant De Kas, Amsterdam")
booking = Form("booking", buttons, [dateField, peopleField, timeField, wishes, email, extras])
dateField = FormControl("Datum", DatePicker("date"))
peopleField = FormControl("Personen", Select("people", [SelectItem("2", "2 personen"), SelectItem("4", "4 personen"), SelectItem("6", "6 personen")], "Hoeveel?", {required: true}))
timeField = FormControl("Tijd", Chips("time", "single", [ChipItem("18", "18:00"), ChipItem("19", "19:00"), ChipItem("20", "20:30")]))
wishes = FormControl("Wensen", TextArea("wishes", "Raamtafel, allergieën…", 3), "Optioneel")
email = FormControl("E-mail", Input("email", "jij@voorbeeld.nl", "email", {required: true, email: true}))
extras = FormControl("Extra", SwitchGroup("extras", [SwitchItem("Aperitief bij aankomst", null, "aperitif"), SwitchItem("Verjaardag", "We zetten een kaarsje op het dessert", "birthday", true)]))
buttons = Buttons([Button("Reserveren", Action([@ToAssistant("Reserveer deze tafel")]), "primary"), Button("Toch niet", Action([@ToAssistant("Laat maar")]), "secondary")])
\`\`\``;

const chart = `Zo ontwikkelde je verbruik zich dit jaar.

\`\`\`openui-lang
root = Card([header, tabs])
header = CardHeader("Verbruik 2026", "Stroom en gas per maand")
tabs = Tabs([t1, t2, t3])
t1 = TabItem("line", "Trend", [line])
t2 = TabItem("area", "Cumulatief", [area])
t3 = TabItem("share", "Verdeling", [pie, stacked])
months = ["jan", "feb", "mrt", "apr", "mei", "jun", "jul", "aug", "sep"]
line = LineChart(months, [Series("Stroom (kWh)", [320, 290, 260, 230, 200, 190, 185, 195, 240]), Series("Gas (m³)", [210, 190, 150, 90, 40, 20, 15, 18, 60])], "natural")
area = AreaChart(months, [Series("Stroom (kWh)", [320, 610, 870, 1100, 1300, 1490, 1675, 1870, 2110])])
pie = PieChart(["Verwarming", "Warm water", "Koken", "Apparaten"], [52, 18, 6, 24], "donut")
stacked = SingleStackedBarChart(["Zon", "Wind", "Gas", "Kolen"], [34, 41, 20, 5])
\`\`\``;

const steps = `Zo zet je de upload-service op.

\`\`\`openui-lang
root = Card([header, how, details, facts, tags, pick])
header = CardHeader("Uploads instellen", "Op de Hermes-server")
how = Steps([s1, s2, s3])
s1 = StepsItem("Kopieer het script", "Zet \`dudan_upload.py\` in \`~/.hermes/\`.")
s2 = StepsItem("Start de service", "\`systemctl --user enable --now dudan-upload\`")
s3 = StepsItem("Controleer", "Tik in dudan op **Uploadservice controleren**.")
details = Accordion([AccordionItem("why", "Waarom een aparte service?", [TextContent("Hermes neemt alleen afbeeldingen aan en maximaal 10 MB per verzoek.")]), AccordionItem("where", "Waar komen de bestanden?", [CodeBlock("text", "~/.hermes/uploads/dudan/")])])
facts = EntityList([{left: "Poort", right: "8645"}, {left: "Maximaal", right: "250 MB"}, {left: "Bewaard", right: "30 dagen"}], "default", {left: "Instelling", right: "Waarde"})
tags = TagBlock(["python3", "systemd", "tailscale"])
pick = ListBlock([ListItem("Stap 1 uitleggen", "Wat doet het script precies?", null, "Vraag", {type: "continue_conversation", context: "Leg stap 1 uit"}), ListItem("Ik gebruik Docker", null, null, null, {type: "continue_conversation"})])
\`\`\``;

// The same four replies in English, for MOCK_LANG=en.
const english = {
  compare: `Here are the three cheapest fixed contracts for your usage.

\`\`\`openui-lang
root = Card([header, table, chart, note, followUps], sources)
header = CardHeader("Energy contracts", "Fixed, 1 year, 2,900 kWh")
table = Table([Col("Supplier", suppliers), Col("Per month", monthly, "number"), Col("Green", green)])
suppliers = ["Supplier A", "Supplier B", "Supplier C"]
monthly = ["€142", "€148", "€156"]
green = @Each(["yes", "partly", "no"], "g", Tag(g, null, "sm", g == "yes" ? "success" : "neutral"))
chart = BarChart(suppliers, [Series("€ per month", [142, 148, 156]), Series("€ last year", [151, 149, 170])], "grouped")
note = Callout("info", "Leaving early", "All three charge €125 if you cancel within the year [1].")
followUps = FollowUpBlock([f1, f2, f3])
f1 = FollowUpItem("Which one is greenest?")
f2 = FollowUpItem("Switch me to Supplier A")
f3 = FollowUpItem("What would a dynamic contract cost?")
sources = [{title: "Early exit fees 2026", sourceName: "ACM", url: "https://www.acm.nl"}]
\`\`\`

Supplier A is the cheapest and saves you €168 a year.`,

  form: `Fill this in and I'll book it.

\`\`\`openui-lang
root = Card([header, booking])
header = CardHeader("Book a table", "Restaurant De Kas, Amsterdam")
booking = Form("booking", buttons, [dateField, peopleField, timeField, wishes, email, extras])
dateField = FormControl("Date", DatePicker("date"))
peopleField = FormControl("Guests", Select("people", [SelectItem("2", "2 guests"), SelectItem("4", "4 guests"), SelectItem("6", "6 guests")], "How many?", {required: true}))
timeField = FormControl("Time", Chips("time", "single", [ChipItem("18", "6:00 pm"), ChipItem("19", "7:00 pm"), ChipItem("20", "8:30 pm")]))
wishes = FormControl("Requests", TextArea("wishes", "Window table, allergies…", 3), "Optional")
email = FormControl("Email", Input("email", "you@example.com", "email", {required: true, email: true}))
extras = FormControl("Extras", SwitchGroup("extras", [SwitchItem("Aperitif on arrival", null, "aperitif"), SwitchItem("Birthday", "We'll put a candle on the dessert", "birthday", true)]))
buttons = Buttons([Button("Book", Action([@ToAssistant("Book this table")]), "primary"), Button("Never mind", Action([@ToAssistant("Never mind")]), "secondary")])
\`\`\``,

  chart: `Here's how your energy use developed this year.

\`\`\`openui-lang
root = Card([header, tabs])
header = CardHeader("Energy use 2026", "Electricity and gas per month")
tabs = Tabs([t1, t2, t3])
t1 = TabItem("line", "Trend", [line])
t2 = TabItem("area", "Cumulative", [area])
t3 = TabItem("share", "Breakdown", [pie, stacked])
months = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep"]
line = LineChart(months, [Series("Electricity (kWh)", [320, 290, 260, 230, 200, 190, 185, 195, 240]), Series("Gas (m³)", [210, 190, 150, 90, 40, 20, 15, 18, 60])], "natural")
area = AreaChart(months, [Series("Electricity (kWh)", [320, 610, 870, 1100, 1300, 1490, 1675, 1870, 2110])])
pie = PieChart(["Heating", "Hot water", "Cooking", "Appliances"], [52, 18, 6, 24], "donut")
stacked = SingleStackedBarChart(["Solar", "Wind", "Gas", "Coal"], [34, 41, 20, 5])
\`\`\``,

  steps: `Here's how to set up the upload service.

\`\`\`openui-lang
root = Card([header, how, details, facts, tags, pick])
header = CardHeader("Set up uploads", "On the Hermes host")
how = Steps([s1, s2, s3])
s1 = StepsItem("Copy the script", "Put \`dudan_upload.py\` in \`~/.hermes/\`.")
s2 = StepsItem("Start the service", "\`systemctl --user enable --now dudan-upload\`")
s3 = StepsItem("Check it", "In dudan, tap **Check the upload service**.")
details = Accordion([AccordionItem("why", "Why a separate service?", [TextContent("Hermes only accepts images, and at most 10 MB per request.")]), AccordionItem("where", "Where do the files go?", [CodeBlock("text", "~/.hermes/uploads/dudan/")])])
facts = EntityList([{left: "Port", right: "8645"}, {left: "Largest file", right: "250 MB"}, {left: "Kept for", right: "30 days"}], "default", {left: "Setting", right: "Value"})
tags = TagBlock(["python3", "systemd", "tailscale"])
pick = ListBlock([ListItem("Explain step 1", "What does the script do?", null, "Ask", {type: "continue_conversation", context: "Explain step 1"}), ListItem("I use Docker", null, null, null, {type: "continue_conversation"})])
\`\`\``,
};

// Replies a model wrote from dudan's OpenUI instructions (samples/), for checking real-world output:
//   "supermarkt" -> table and stacked bar, "backup" -> markdown steps and a radio form,
//   "energieverbruik" -> donut chart and entity list, "offerte" -> the real Hermes reply to an
//   attached PDF quote (table and entity list)
const sample = (name) => readFileSync(new URL(`./samples/${name}.md`, import.meta.url), "utf8");

const fence = (text, block) => text + "\n\n```openui-lang\n" + block + "\n```";
const groceries = (en, milk) => {
  const items = [
    ...(milk ? [["milk", en ? "Milk" : "Melk", "1 l"]] : []),
    ...(milk ? [["eggs", en ? "Eggs" : "Eieren", "10"], ["dog-food", en ? "Dog food" : "Hondenvoer", "2 kg"]]
      : [["dog-food", en ? "Dog food" : "Hondenvoer", "2 kg"], ["eggs", en ? "Eggs" : "Eieren", "10"]]),
    ["coffee", en ? "Coffee" : "Koffie", en ? "Beans" : "Bonen"],
  ];
  return fence(milk ? (en ? "Milk is on the list." : "Melk staat op de lijst.") : (en ? "Here's your list." : "Hier is je lijst."),
    `root = SavedCard("groceries", [header, list])
header = CardHeader("${en ? "Groceries" : "Boodschappen"}")
list = CheckBoxGroup("list", [${items.map(([name, label, note]) => `CheckBoxItem("${label}", "${note}", "${name}")`).join(", ")}])`);
};
const plan = (en, revised) => {
  const text = en
    ? `## Saturday\n\n- 09:30 Market in Haarlem\n- 12:30 Lunch by the river\n- 15:00 Dune walk, **8 km**\n\n## Sunday\n\n${revised ? "Nothing planned. Sleep in and read." : "1. Museum at 11:00\n2. Train home at 16:12"}\n\n## Bring\n\n| Item | Who |\n|---|---|\n| Rain jackets | Alex |\n| Tickets | Robin |`
    : `## Zaterdag\n\n- 09:30 Markt in Haarlem\n- 12:30 Lunch aan het Spaarne\n- 15:00 Duinwandeling, **8 km**\n\n## Zondag\n\n${revised ? "Niets gepland. Uitslapen en lezen." : "1. Museum om 11:00\n2. Trein terug om 16:12"}\n\n## Meenemen\n\n| Wat | Wie |\n|---|---|\n| Regenjassen | Alex |\n| Kaartjes | Robin |`;
  return fence(revised ? (en ? "Sunday is free now." : "Zondag is nu vrij.") : (en ? "I wrote it down for you." : "Ik heb het voor je uitgeschreven."),
    `root = Document("weekend-plan", "${en ? "Weekend in Haarlem" : "Weekend Haarlem"}", ${JSON.stringify(text)})`);
};
/** Two screens of a made-up app, from plain shapes. The revision has a third. */
const design = (en, more) => {
  const card = (y, title, line, color) => `Box(24, ${y}, 342, 96, "#FFFFFF", 20, "#E3E6EC"), Oval(40, ${y + 24}, 48, 48, "${color}"), Words("${title}", 104, ${y + 24}, 18, "#14161B", "medium"), Words("${line}", 104, ${y + 50}, 14, "#6A7080")`;
  return fence(en ? (more ? "I added a screen for a trip." : "Here are the first screens.") : (more ? "Er is een scherm voor een reis bij." : "Dit zijn de eerste schermen."),
    `root = Design("trip-app", "${en ? "Trip planner app" : "Reisplanner-app"}", [home, plan${more ? ", trip" : ""}])
home = Frame("${en ? "Home" : "Start"}", 390, 700, [Box(0, 0, 390, 210, "#3557E0"), Words("${en ? "Where to next?" : "Waar gaan we heen?"}", 24, 84, 30, "#FFFFFF", "bold"), Words("${en ? "Three trips are planned" : "Er staan drie reizen klaar"}", 24, 130, 16, "#D5DEFF"), ${card(180, "Haarlem", en ? "Saturday and Sunday" : "Zaterdag en zondag", "#FFB454")}, ${card(292, "Terschelling", en ? "A week in May" : "Een week in mei", "#58C9A5")}, ${card(404, "Gent", en ? "Not booked yet" : "Nog niet geboekt", "#E58AC1")}, Box(24, 612, 342, 56, "#14161B", 28), Words("${en ? "Plan a trip" : "Plan een reis"}", 24, 629, 17, "#FFFFFF", "medium", 342, "center")], "#F5F6FA")
plan = Frame("${en ? "New trip" : "Nieuwe reis"}", 390, 700, [Words("${en ? "New trip" : "Nieuwe reis"}", 24, 72, 28, "#14161B", "bold"), Box(24, 130, 342, 56, "#FFFFFF", 16, "#C9CFDB"), Words("${en ? "City or region" : "Stad of streek"}", 44, 148, 16, "#8A90A0"), Line(24, 230, 366, 230, "#E3E6EC", 1), Words("${en ? "Who is coming?" : "Wie gaan er mee?"}", 24, 254, 18, "#14161B", "medium"), Oval(24, 292, 56, 56, "#FFB454"), Oval(92, 292, 56, 56, "#58C9A5"), Oval(160, 292, 56, 56, null, "#8A90A0"), Words("+", 160, 302, 26, "#8A90A0", "normal", 56, "center")], "#F5F6FA")${more ? `
trip = Frame("${en ? "Trip" : "Reis"}", 390, 700, [Box(0, 0, 390, 260, "#FFB454"), Words("Haarlem", 24, 190, 34, "#14161B", "bold"), ${card(290, en ? "Market" : "Markt", "09:30", "#3557E0")}, ${card(402, en ? "Lunch by the river" : "Lunch aan het Spaarne", "12:30", "#58C9A5")}], "#F5F6FA")` : ""}`);
};

/** Works from what the user wrote in the weekend plan, as the instructions give it, and adds one line. */
function closing(instructions, en) {
  const data = JSON.parse(String(instructions).split("## Saved cards and documents")[1]?.match(/\n\n(\{.*\})\s*$/s)?.[1] ?? "{}");
  const text = data.documents?.["weekend-plan"]?.current_content?.[0];
  if (!text) return en ? "I don't have your text." : "Ik heb je tekst niet.";
  return fence(en ? "I added a closing line to your text." : "Er staat een slotzin onder je tekst.",
    `root = Document("weekend-plan", "${en ? "Weekend in Haarlem" : "Weekend Haarlem"}", ${JSON.stringify(text.trimEnd() + (en ? "\n\nHave a lovely weekend!" : "\n\nFijn weekend!"))})`);
}

/** A document that mixes text, boxes and controls. The revision has new prose, one more item and another order. */
const party = (en, milk) => {
  const t = (e, n) => JSON.stringify(en ? e : n);
  const intro = milk ? t("Six guests are coming, and Sam brings the **grill**.", "Er komen zes gasten en Sam neemt de **barbecue** mee.")
    : t("Four guests are coming. We start at 16:00.", "Er komen vier gasten. We beginnen om 16:00.");
  const shop = milk ? t("## Shopping\n\n- [ ] Milk\n- [ ] Lemonade\n- [ ] Dog food", "## Boodschappen\n\n- [ ] Melk\n- [ ] Limonade\n- [ ] Hondenvoer")
    : t("## Shopping\n\n- ☐ Dog food\n- [ ] Lemonade\n- [x] Charcoal", "## Boodschappen\n\n- ☐ Hondenvoer\n- [ ] Limonade\n- [x] Houtskool");
  const sample = t("## How to write a box\n\n```\n- [ ] sample line\n```", "## Zo schrijf je een vakje\n\n```\n- [ ] voorbeeldregel\n```");
  return fence(milk ? (en ? "I revised the plan." : "Ik heb het plan bijgewerkt.") : (en ? "The plan is ready." : "Het plan is klaar."),
    `root = Document("garden-party", ${t("Garden party", "Tuinfeest")}, [intro, ${milk ? "when, shop" : "shop, when"}, note, ask, sample])
intro = ${intro}
shop = ${shop}
when = RadioGroup("day", [RadioItem(${t("Saturday", "Zaterdag")}, "", "sat"), RadioItem(${t("Sunday", "Zondag")}, "", "sun")], "sat")
note = Input("note", ${t("Note to self", "Eigen notitie")})
ask = Buttons([Button(${t("Ask about the weather", "Vraag naar het weer")}, Action([@ToAssistant(${t("What will the weather be?", "Wat wordt het weer?")})]))])
sample = ${sample}`);
};
const packing = (en) => fence(en ? "Here is the note." : "Hier is de notitie.",
  `root = Document("packing", "${en ? "Packing note" : "Paklijst"}", ${JSON.stringify(en ? "Leave at nine.\n\n## Bag\n\n- ☐ Tent\n- ☑ Torch\n\n## Car\n\n1. Fuel\n2. Tyres" : "Vertrek om negen uur.\n\n## Tas\n\n- ☐ Tent\n- ☑ Zaklamp\n\n## Auto\n\n1. Tanken\n2. Banden")})`);
/** Only what the app sent with this turn: the mock keeps no ticks of its own. */
function ticked(instructions, en) {
  const line = String(instructions).split("\n").find((l) => l.startsWith('{"cards"') || l.startsWith('{"documents"'));
  const data = line ? JSON.parse(line) : {};
  const doc = data.documents?.["garden-party"];
  if (doc) {
    const flat = (groups) => Object.values(groups).flat().join(", ") || (en ? "nothing" : "niets");
    return en ? `Ticked in the plan: ${flat(doc.on)}. Open: ${flat(doc.off)}.` : `Afgevinkt in het plan: ${flat(doc.on)}. Open: ${flat(doc.off)}.`;
  }
  const card = data.cards?.groceries;
  if (!card) return en ? "This turn came without a card." : "Deze beurt kwam zonder kaart.";
  const list = (names) => names.join(", ") || (en ? "nothing" : "niets");
  return en ? `Still to get: ${list(card.off.list)}. Ticked: ${list(card.on.list)}.` : `Nog te halen: ${list(card.off.list)}. Afgevinkt: ${list(card.on.list)}.`;
}

/** An OpenUI reply for [question] in [lang] ("nl" or "en"), or null to fall back to the plain markdown answer. */
export function openUiReply(question, instructions, lang = "nl") {
  if (!instructions || !String(instructions).includes("openui-lang")) return null;
  const replies = lang === "en" ? english : { compare, form, chart, steps };
  const en = lang === "en";
  if (/still need|nog nodig/i.test(question)) return ticked(instructions, en);
  if (/closing line|slotzin/i.test(question)) return closing(instructions, en);
  if (/draw|teken|third screen|derde scherm/i.test(question)) return design(en, /third|derde/i.test(question));
  if (/garden party|tuinfeest/i.test(question)) return party(en, /\b(milk|melk)\b/i.test(question));
  if (/packing note|paklijst/i.test(question)) return packing(en);
  if (/\b(milk|melk)\b/i.test(question)) return groceries(en, true);
  if (/groceries|boodschappen/i.test(question)) return groceries(en, false);
  if (/\b(sunday|zondag)\b/i.test(question)) return plan(en, true);
  if (/weekend ?plan/i.test(question)) return plan(en, false);
  if (/supermarkt/i.test(question)) return sample("supermarkets");
  if (/backup/i.test(question)) return sample("backups");
  if (/energieverbruik/i.test(question)) return sample("energy");
  if (/offerte/i.test(question)) return sample("hermes-quote");
  if (/formulier|\bform\b/i.test(question)) return replies.form;
  if (/grafiek|chart|verbruik/i.test(question)) return replies.chart;
  if (/stappen|steps|instellen|setup/i.test(question)) return replies.steps;
  if (/vergelijk|compare|goedkoop|cheap|contract/i.test(question)) return replies.compare;
  return null;
}

/** The mock's answer to a turn that carries Hermes-style file notes: it names each file it got. */
export function fileReply(question, lang = "nl") {
  const files = [...question.matchAll(/\[The user sent (?:a document|a text document|an audio file attachment|a video attachment): '(.*?)'\. It is saved at: (.+?)\. Its/g)];
  if (!files.length) return null;
  if (lang === "en") {
    // Names only: the paths point into the mock's temp folder on the development machine.
    const one = files.length === 1;
    return `Got ${one ? "it" : `all ${files.length}`}. ${one ? "It's" : "They're"} on the Hermes host now, where I can open ${one ? "it" : "them"} with my own tools:\n\n` +
      files.map(([, name]) => `- **${name}**`).join("\n") +
      `\n\nWhat should I start with?`;
  }
  return `Ik heb ${files.length === 1 ? "je bestand" : `${files.length} bestanden`} ontvangen:\n\n` +
    files.map(([, name, path]) => `- **${name}** op \`${path}\``).join("\n") +
    `\n\nIn de echte Hermes lees ik ${files.length === 1 ? "het" : "ze"} nu met mijn eigen tools.`;
}
