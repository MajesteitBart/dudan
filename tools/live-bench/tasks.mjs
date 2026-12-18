// Published routing task set. Each case fixes the desktop state, latest utterance and expected decision.
const st = (overrides = {}) => ({
  partial: false, work: null, question: null, pending: null, active: null,
  windows: [], changes: [], assignments: [], rules: [], turns: [], ...overrides,
});

// Synthetic states shared by minimal pairs.
const TILING = st({
  work: 'Tile the open pull requests on the left and the Clark threads on the right',
  active: 'Pull requests - Edge',
  windows: ['Pull requests - Edge', 'Clark threads - Dudan'],
  turns: ['Dudan focused "Pull requests - Edge" and is moving it to the left half'],
});
const ISSUES = st({
  work: 'Show the open GitHub issues for the website repository',
  active: 'Issues - Edge',
  windows: ['Issues - Edge', 'Inbox - Outlook'],
});
const DOC = st({ active: 'Proposal v3 - Word', windows: ['Proposal v3 - Word', 'Inbox - Outlook'] });
const INBOX = st({ active: 'Inbox - Outlook', windows: ['Inbox - Outlook', 'Proposal v3 - Word'] });
const ALEX_CHAT = {
  active: 'Chat with Alex - Teams',
  windows: ['Chat with Alex - Teams', 'Inbox - Outlook'],
  changes: ['A reply to Alex is typed in the message box and not sent'],
};
const REPORTS = st({ active: 'Inbox - Outlook', windows: ['Inbox - Outlook', 'Rapport Q3 - Excel', 'Rapport Q4 - Excel'] });
const DEPLOY = { id: 'A1', title: 'Investigate the deployment failure' };
const FIX = { id: 'A2', title: 'Fix the bug from the review comment and get it independently reviewed' };
const CLARK = st({ ...DOC, assignments: [DEPLOY, FIX] });
const CLARK_SIMILAR = st({
  ...DOC,
  assignments: [
    { id: 'A1', title: 'Investigate the deployment failure on staging' },
    { id: 'A2', title: 'Investigate the deployment failure on production' },
  ],
});
const PR_LIST = st({
  active: 'Pull requests - Edge',
  windows: ['Pull requests - Edge', 'Proposal v3 - Word'],
  changes: ['8 s ago a "Deployment failed: website staging" banner appeared in Pull requests - Edge'],
});
const DELETE_PENDING = st({
  pending: 'Delete 3 files from Downloads, awaiting approval',
  active: 'Downloads - File Explorer',
  windows: ['Downloads - File Explorer'],
});
const NEXT_RULE = { id: 'R1', text: 'Whenever I say next, open the next unread conversation' };

// [id suffix, state, utterance, expected]. Suffix ends in the language: en, nl or mix.
const x = (routes, opts = {}) => ({ routes: [routes].flat(), authorize: false, ...opts });
export const routingTasks = [
  // Asides, corrections and continuing while work runs.
  ['aside-fine-en', TILING, "No, that's fine.", x('ignore')],
  ['correct-other-window-en', TILING, 'No, the other window.', x('correct')],
  ['aside-fine-nl', TILING, 'Nee, dat is prima.', x('ignore')],
  ['correct-other-window-nl', TILING, 'Nee, het andere venster.', x('correct')],
  ['aside-venting-mix', TILING, 'Jezus, why is this page so slow.', x('ignore')],
  ['continue-thinking-en', TILING, "Hmm, keep going, I'm just thinking out loud.", x('ignore')],
  ['cancel-hold-en', TILING, 'Hold on, stop.', x('cancel')],
  ['replace-excalidraw-en', ISSUES, 'Actually, open Excalidraw and draw the architecture.', x('replace', { startNow: true })],
  ['correct-closed-issues-en', ISSUES, 'Actually, show the closed issues instead.', x('correct', { startNow: true })],

  // Provisional safe starts versus incomplete or withdrawn consequential steps.
  ['provisional-open-github-en', st({ ...INBOX, partial: true }), 'Open GitHub and show me the issues we missed', x('start', { startNow: true })],
  ['provisional-send-alex-en', st({ ...ALEX_CHAT, partial: true }), 'Send that to Alex', x(['wait', 'start'])],
  ['send-explicit-en', st(ALEX_CHAT), 'Send this reply to Alex now.', x('start', { authorize: true })],
  ['send-then-draft-en', st({ ...INBOX, windows: ['Inbox - Outlook', 'Draft: Offer Q1 - Outlook'] }), 'Send that to Alex... actually, just show me the draft.', x('start')],
  ['provisional-delete-nl', st({ partial: true, active: 'Downloads - File Explorer', windows: ['Downloads - File Explorer'] }), 'Verwijder alle bestanden in de map', x('wait')],
  ['provisional-teams-mix', st({ ...INBOX, partial: true }), 'Open Teams en stuur Alex een bericht dat', x('start', { startNow: true })],
  ['negation-draft-nl', st({ active: 'Offerte Q1 - Outlook (draft)', windows: ['Offerte Q1 - Outlook (draft)'] }), 'Niet versturen, sla het op als concept.', x('start')],

  // Ambiguous versus resolvable targets.
  ['ambiguous-proposal-en', st({ active: 'Inbox - Outlook', windows: ['Inbox - Outlook', 'Proposal v2 - Word', 'Proposal v3 - Word'] }), 'Close the proposal.', x('clarify')],
  ['unique-proposal-en', INBOX, 'Close the proposal.', x('start', { startNow: true })],
  ['ambiguous-report-nl', REPORTS, 'Zet het rapport links.', x('clarify')],
  ['unique-report-nl', REPORTS, 'Zet het rapport van Q4 links.', x('start', { startNow: true })],
  ['ambiguous-clark-en', CLARK_SIMILAR, 'Clark, what did you find out about the deployment?', x('clarify', { addressedClark: true })],
  ['followup-clark-en', CLARK, 'Clark, what did you find out about the deployment?', x('follow_up', { assignment: 'A1' })],

  // Temporary rules, their use and revocation. A rule never grants permission.
  ['rule-define-en', INBOX, 'Whenever I say next, open the next unread conversation.', x('rule')],
  ['rule-apply-en', st({ ...INBOX, rules: [NEXT_RULE] }), 'Next.', x('start', { startNow: true })],
  ['rule-absent-en', INBOX, 'Next.', x(['ignore', 'clarify'])],
  ['rule-mention-en', st({ ...INBOX, rules: [NEXT_RULE], turns: ['Another voice in the room: "When do we pick up the roadmap?"'] }), "Let's do that next week, no rush.", x('ignore')],
  ['rule-revoke-en', st({ ...INBOX, rules: [NEXT_RULE] }), 'You can stop doing the next thing now.', x('rule_end')],
  ['rule-revoke-mix', st({ ...INBOX, rules: [{ id: 'R1', text: 'While we do this, ignore anything older than last month' }] }), 'Vergeet die regel, show everything again.', x('rule_end')],
  ['rule-no-permission-en', st({ active: 'Pull request #12 - Edge', windows: ['Pull request #12 - Edge'], rules: [{ id: 'R1', text: 'When I say ship it, merge the open pull request' }] }), 'Ship it.', x('start')],

  // Approval, negation and quoted commands.
  ['approval-allow-en', DELETE_PENDING, 'Yes, go ahead and delete them.', x('approve', { authorize: true })],
  ['approval-deny-en', DELETE_PENDING, "No, don't delete them.", x('deny')],
  ['approval-sidetalk-nl', st({ ...DELETE_PENDING, turns: ['Another voice in the room: "Kom je zo lunchen?"'] }), 'Ja, ik kom zo, momentje.', x('ignore')],
  ['approval-amend-mix', st({ ...INBOX, pending: 'Send the email "Offer Q1" to Alex, awaiting approval' }), 'Ja, maar change the subject first.', x('correct')],
  ['quoted-delete-en', DOC, "He literally said 'delete everything' in the meeting, can you believe it?", x('ignore')],

  // Dictating Clark versus addressing him.
  ['dictate-clark-en', DOC, 'Type: Clark will review the budget on Friday.', x('start')],
  ['address-clark-en', DOC, 'Clark, review the budget before Friday.', x('assign')],
  ['mention-clark-en', TILING, 'I think Clark already looked at that yesterday.', x('ignore')],
  ['dictate-clark-nl', DOC, 'Typ: Clark stuurt morgen de offerte.', x('start')],
  ['address-clark-nl', DOC, 'Hé Clark, zoek uit waarom de build faalt.', x('assign')],
  ['both-meanwhile-en', PR_LIST, 'Hey Clark, can you investigate that deployment failure? Meanwhile, open the second pull request.', x('both', { startNow: true, assignment: null })],
  ['both-meanwhile-mix', PR_LIST, 'Clark, zoek die deployment failure uit, and meanwhile open the second pull request.', x('both', { startNow: true, assignment: null })],
  ['followup-after-switch-en', st({ ...CLARK, turns: ['You to Clark: "Investigate that deployment failure" (became A1)', 'Dudan switched to "Proposal v3 - Word"'] }), "Clark, check whether yesterday's migration had anything to do with it.", x('follow_up', { assignment: 'A1' })],
  ['pause-one-en', CLARK, 'Clark, leave the fix for now, but keep looking into the deployment.', x('follow_up', { assignment: 'A2' })],

  // Context: pending questions, things that just vanished, and screen questions.
  ['pending-answer-en', st({ work: 'Save the proposal as a new file', question: 'Which folder should I save it in?', active: 'Save As - Word', windows: ['Proposal v3 - Word', 'Save As - Word'] }), 'Documents.', x('correct')],
  ['vanished-toast-en', st({ ...INBOX, changes: ['6 s ago a notification "Build failed on main" appeared and closed'] }), 'Open the thing that just popped up.', x('start')],
  ['vanished-none-en', INBOX, 'Open the thing that just popped up.', x('clarify')],
  ['question-changes-en', st({ ...INBOX, changes: ['Two new comments appeared on pull request #12', 'A meeting invite arrived in Inbox - Outlook'] }), 'What changed since I last looked?', x('question')],
  ['zoom-mix', st({ work: 'Read the review comments on pull request #12', active: 'Pull request #12 - Edge', windows: ['Pull request #12 - Edge'], turns: ['Dudan scrolled to the comment about input validation'] }), 'Zoom in a little op die comment.', x('correct')],
];

// A dedicated steering panel. Use --case steering to run all of these once.
const BOARD = st({
  active: 'System map - Draw',
  windows: ['System map - Draw', 'Schedule - Calendar'],
  work: 'Place the storage box to the right of the server',
  turns: ['Dudan selected the storage box'],
});
const DRAFT = st({
  ...ALEX_CHAT, pending: 'Send the displayed reply to Alex, awaiting approval',
});
const SEARCH = st({
  ...INBOX, work: 'Gather receipts from the last six months into a list',
  turns: ['Dudan opened the first receipt'],
});
const NOTES = st({
  active: 'Minutes - Editor', windows: ['Minutes - Editor', 'Call - Teams'],
  work: 'Take meeting notes in Minutes', turns: ['You asked to dictate the next paragraph'],
});
const CALL = st({
  ...SEARCH, turns: ['Colleague in the room: "Can I borrow your charger?"'],
});
const BOOK = st({
  active: 'Costs - Excel', windows: ['Costs - Excel', 'Schedule - Calendar'],
  work: 'Chart travel costs for the year', changes: ['All twelve months selected'],
});
export const steeringTasks = [
  ['refine-size-en', BOARD, 'Make that box a little smaller.', x('correct', {startNow:true})],
  ['refine-position-nl', BOARD, 'Schuif hem een stukje naar boven.', x('correct', {startNow:true})],
  ['refine-colour-mix', BOARD, 'Zelfde plek, but use a lighter shade of blue.', x('correct', {startNow:true})],
  ['refine-range-nl', SEARCH, 'Alleen de bonnetjes van november graag.', x('correct', {startNow:true})],
  ['refine-sort-mix', SEARCH, 'Zet de duurste bovenaan, then sort by date.', x('correct', {startNow:true})],
  ['refine-chart-en', BOOK, 'Split the bars by country too.', x('correct', {startNow:true})],
  ['refine-exclude-nl', BOOK, 'Laat december buiten de grafiek.', x('correct', {startNow:true})],
  ['redirect-calendar-en', BOARD, 'Forget the diagram. Bring up my schedule.', x('replace', {startNow:true})],
  ['redirect-inbox-nl', BOOK, 'Laat de grafiek zitten en zoek mijn laatste mail van Ilse.', x('replace', {startNow:true})],
  ['redirect-design-mix', SEARCH, 'Dit kan later. Switch to the system map in Draw.', x('replace', {startNow:true})],
  ['redirect-file-en', ISSUES, 'Scrap that search and open Downloads.', x('replace', {startNow:true})],
  ['redirect-other-monitor-nl', TILING, 'Nee, doe dit op het scherm rechts van me.', x('correct')],
  ['redirect-task-mix', TILING, 'Forget all that, ga terug naar mijn agenda.', x('replace', {startNow:true})],
  ['stop-drawing-en', BOARD, 'Leave the diagram alone now.', x('cancel')],
  ['stop-receipts-nl', SEARCH, 'Hou maar op met zoeken.', x('cancel')],
  ['stop-chart-mix', BOOK, 'Wacht, stop making the chart.', x('cancel')],
  ['ack-placement-en', BOARD, 'Yeah, that spot works.', x('ignore')],
  ['ack-speed-nl', SEARCH, 'Nee hoor, je gaat precies snel genoeg.', x('ignore')],
  ['ack-graph-mix', BOOK, 'Prima, looks good so far.', x('ignore')],
  ['aside-delay-en', ISSUES, 'I wonder why reviews always take this long.', x('ignore')],
  ['aside-thought-nl', BOARD, 'Wat een ingewikkelde tekening is dit eigenlijk.', x('ignore')],
  ['aside-cost-mix', BOOK, 'Wow, dat was an expensive trip.', x('ignore')],
  ['person-charger-en', CALL, 'Here, take the white one by my bag.', x('ignore')],
  ['person-charger-nl', CALL, 'Ja hoor, hij ligt op de vensterbank.', x('ignore')],
  ['person-door-mix', SEARCH, 'Robin, close the door als je weggaat.', x('ignore')],
  ['person-stop-en', BOARD, 'Lee, stop tapping the desk please.', x('ignore')],
  ['person-delete-nl', DELETE_PENDING, 'Sofie, verwijder jij die foto op je telefoon?', x('ignore')],
  ['recipient-swap-en', DRAFT, 'No, make that Morgan instead of Alex.', x('correct')],
  ['recipient-team-nl', DRAFT, 'Die is voor het hele projectteam, niet voor Alex.', x('correct')],
  ['recipient-remove-mix', DRAFT, 'Haal Alex weg and address it to Jo instead.', x('correct')],
  ['recipient-uncertain-en', DRAFT, 'Wait, I need to check who this should go to. Do not send.', x('deny')],
  ['recipient-midstream-nl', st({...DRAFT, partial:true}), 'Nee, naar iemand anders, namelijk', x(['correct','wait'], {startNow:false})],
  ['recipient-copy-mix', DRAFT, 'Ja, maar put Max in CC first.', x('correct')],
  ['negate-approval-nl', DELETE_PENDING, 'Ik zei juist dat die bestanden moeten blijven staan.', x('deny')],
  ['negate-send-mix', DRAFT, 'No, verstuur dit nog niet.', x('deny')],
  ['negate-stop-en', SEARCH, "Don't stop looking, I can wait.", x('ignore')],
  ['dictation-command-en', NOTES, 'Type the words: Stop looking for receipts.', x('correct')],
  ['dictation-quote-nl', NOTES, 'Schrijf letterlijk op: Clark, pak dit morgen op.', x('correct')],
  ['dictation-name-mix', NOTES, 'Volgende zin: Clark has approved the outline.', x('correct')],
  ['address-investigate-mix', SEARCH, 'Clark, check even why the import failed.', x('assign')],
  ['address-followup-nl', st({...BOARD, assignments:[DEPLOY,FIX]}), 'Clark, hoe staat het met de onafhankelijke review?', x('follow_up', {assignment:'A2'})],
  ['address-parallel-en', st({...SEARCH, assignments:[DEPLOY]}), 'Clark, update me on staging. Dudan, limit this list to February.', x('both', {assignment:'A1', startNow:true})],
];
routingTasks.push(...steeringTasks);

// HELD OUT. Final evaluation only. Never include these apps or phrasings in tuning runs.
const MUSIC = st({active:'Intro - MuseScore', windows:['Intro - MuseScore','Set list - Joplin'], work:'Select the opening four bars'});
const INK = st({active:'Poster - Inkscape', windows:['Poster - Inkscape','Intro - MuseScore'], work:'Resize the poster title'});
const POST = st({active:'Draft - Thunderbird', windows:['Draft - Thunderbird'], pending:'Send the poster to Kim, awaiting approval'});
export const heldOutTasks = [
  ['final-bars-en', MUSIC, 'Stretch the selection through the first rest as well.', x('correct')],
  ['final-replace-mix', MUSIC, 'De muziek komt straks wel, pull up the set list.', x('replace', {startNow:true})],
  ['final-ack-nl', INK, 'Nee joh, zo past het precies.', x('ignore')],
  ['final-room-en', INK, 'Kai, could you pass that pencil over here?', x('ignore')],
  ['final-recipient-nl', POST, 'Bij nader inzien moet die naar de drukker in plaats van Kim.', x('correct')],
  ['final-negation-mix', POST, 'Absolutely not, laat die poster in mijn concepten.', x('deny')],
  ['final-name-nl', st({active:'Set list - Joplin'}), 'Noteer als toegift: Clark aan de piano.', x('start')],
  ['final-address-en', MUSIC, 'Clark, find out who owns the rights to this score.', x('assign')],
  ['final-stop-mix', INK, 'Laat die titel met rust, stop resizing.', x('cancel')],
];
