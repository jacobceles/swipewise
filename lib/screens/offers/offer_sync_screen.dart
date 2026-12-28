import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../models/card.dart';
import '../../offers/offer_models.dart';
import '../../offers/offer_notifications.dart';
import '../../offers/offer_providers.dart';
import '../../offers/offer_run.dart';
import '../../theme/app_theme.dart';
import '../../widgets/card_art_thumb.dart';
import 'bank_page_window.dart';
import 'offer_bank_page.dart';
import 'offer_bank_row.dart';
import 'offer_texts.dart';
import 'offer_widgets.dart';

/// One sync from sign-in to its result.
class OfferSyncScreen extends ConsumerStatefulWidget {
  const OfferSyncScreen(this.login, {super.key});

  final OfferLogin login;

  @override
  ConsumerState<OfferSyncScreen> createState() => _OfferSyncScreenState();
}

class _OfferSyncScreenState extends ConsumerState<OfferSyncScreen> {
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) => _start());
  }

  void _start() {
    if (mounted) ref.read(offerSyncProvider.notifier).start(widget.login);
  }

  Future<void> _back(OfferRun? run) async {
    if (run == null) return;
    if (run.step == OfferStep.signIn &&
        await ref.read(offerBankViewProvider).back()) {
      return;
    }
    run.stop();
  }

  @override
  Widget build(BuildContext context) {
    // The sync before may still be there while this screen replaces its own.
    final last = ref.watch(offerSyncProvider);
    final sync = last?.login == widget.login ? last : null;
    final bank = widget.login.bank;
    final run = sync?.run;
    final result = sync?.result;
    return PopScope(
      canPop: result != null,
      onPopInvokedWithResult: (popped, _) {
        if (!popped) _back(run);
      },
      child: Scaffold(
        backgroundColor: AppColors.background,
        body: SafeArea(
          child: result != null
              ? _Result(bank: bank, result: result, onAgain: _start)
              : switch (run?.step) {
                  OfferStep.signIn => _SignIn(widget.login, run!),
                  OfferStep.different when run!.difference != null =>
                    _Different(bank, run),
                  OfferStep.choosing when run!.cardsToChoose.isNotEmpty =>
                    _WhichCards(bank, run),
                  OfferStep.matching when run!.questions.isNotEmpty => _Match(
                    bank,
                    run,
                    // A new question starts without the last one's choice.
                    key: ValueKey(run.questions.first.id),
                  ),
                  OfferStep.adding => _Adding(run!),
                  _ => _Working(bank, run),
                },
        ),
      ),
    );
  }
}

class _SignIn extends ConsumerWidget {
  const _SignIn(this.login, this.run);

  final OfferLogin login;
  final OfferRun run;

  /// Which login to use, for someone with more than one here.
  String? _which(WidgetRef ref) {
    final logins = ref.watch(offerLoginCardsProvider).value ?? const {};
    if (!logins.keys.any((l) => l.bank == login.bank && l != login)) {
      return null;
    }
    final cards = loginCardsText(
      logins[login] ?? const [],
      ref.watch(offerWalletProvider),
    );
    return cards == null
        ? 'Sign in with your other ${login.bank.label} login'
        : 'Sign in with the login for $cards';
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) => Column(
    children: [
      Padding(
        padding: const EdgeInsets.fromLTRB(4, 4, 16, 8),
        child: Row(
          children: [
            IconButton(
              tooltip: 'Close',
              icon: const Icon(LucideIcons.x, size: 22),
              color: AppColors.foreground,
              onPressed: run.stop,
            ),
            Expanded(
              child: Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 14,
                  vertical: 9,
                ),
                decoration: BoxDecoration(
                  color: AppColors.secondary,
                  borderRadius: BorderRadius.circular(kRadiusPill),
                ),
                child: Row(
                  children: [
                    const Icon(
                      LucideIcons.lock,
                      size: 13,
                      color: AppColors.offer,
                    ),
                    const SizedBox(width: 7),
                    Expanded(
                      // Shrunk, never cut: the end of an address says whose
                      // it is.
                      child: FittedBox(
                        fit: BoxFit.scaleDown,
                        alignment: Alignment.centerLeft,
                        child: Text(
                          run.host.isEmpty ? login.bank.host : run.host,
                          style: AppText.bodyMd().copyWith(fontSize: 13),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
      if (_which(ref) case final which?)
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 10),
          child: Text(
            which,
            textAlign: TextAlign.center,
            style: AppText.bodyMd().copyWith(fontWeight: FontWeight.w600),
          ),
        ),
      const Expanded(child: BankPageWindow()),
      Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        child: Text(
          "Your password goes to ${login.bank.label}. SwipeWise doesn't save it.",
          textAlign: TextAlign.center,
          style: AppText.bodySm(),
        ),
      ),
    ],
  );
}

/// Opening the bank or reading its list: nothing to do but wait.
class _Working extends StatelessWidget {
  const _Working(this.bank, this.run);

  final OfferBank bank;
  final OfferRun? run;

  @override
  Widget build(BuildContext context) {
    final run = this.run;
    final reading = run?.step == OfferStep.reading;
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 34, 16, 20),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: Center(
              child: SingleChildScrollView(
                child: Column(
                  children: [
                    const CircularProgressIndicator(),
                    const SizedBox(height: 24),
                    Text(
                      reading ? 'Reading your offers' : 'Opening ${bank.label}',
                      textAlign: TextAlign.center,
                      style: AppText.titleLg(),
                    ),
                    const SizedBox(height: 6),
                    Text(
                      run?.offline ?? false
                          ? _offlineText
                          : reading && run!.cards.length > 1
                          ? 'Card ${run.current + 1} of ${run.cards.length}. '
                                '$_keepOpenText'
                          : _keepOpenText,
                      textAlign: TextAlign.center,
                      style: AppText.bodyMd(color: AppColors.mutedFg),
                    ),
                  ],
                ),
              ),
            ),
          ),
          OutlinedButton(onPressed: run?.stop, child: const Text('Stop')),
        ],
      ),
    );
  }
}

const _keepOpenText = 'Keep SwipeWise open until this finishes.';
const _offlineText = "You're offline. We'll continue when you're back.";

class _Match extends ConsumerStatefulWidget {
  const _Match(this.bank, this.run, {super.key});

  final OfferBank bank;
  final OfferRun run;

  @override
  ConsumerState<_Match> createState() => _MatchState();
}

class _MatchState extends ConsumerState<_Match> {
  /// A wallet card's id, or [_other].
  String? _picked;
  bool _saving = false;
  static const _other = '';

  Future<void> _answer(String? walletCardId, {bool skip = false}) async {
    if (_saving) return;
    setState(() => _saving = true);
    await widget.run.answer(walletCardId, skip: skip);
  }

  @override
  Widget build(BuildContext context) {
    final asked = widget.run.questions.first;
    final wallet = ref.watch(offerWalletProvider);
    final picked = _picked;
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 16, 16, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: ListView(
              children: [
                Text('Which card is this?', style: AppText.titleLg()),
                const SizedBox(height: 16),
                Text(
                  '${widget.bank.label} calls it',
                  style: AppText.bodyMd(color: AppColors.mutedFg),
                ),
                const SizedBox(height: 8),
                OfferBox(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(asked.label, style: AppText.titleMd()),
                      if (asked.lastFour != null)
                        Text('•••• ${asked.lastFour}', style: AppText.monoXs()),
                    ],
                  ),
                ),
                const SizedBox(height: 20),
                Text(
                  'In your wallet, it could be',
                  style: AppText.bodyMd(color: AppColors.mutedFg),
                ),
                const SizedBox(height: 8),
                for (final c in widget.run.choices)
                  _Choice(
                    name: c.name,
                    under: c.lastFour == null
                        ? 'No digits saved'
                        : '•••• ${c.lastFour}',
                    card: wallet[c.id],
                    selected: picked == c.id,
                    onTap: () => setState(() => _picked = c.id),
                  ),
                _Choice(
                  name: "It's another card",
                  selected: picked == _other,
                  onTap: () => setState(() => _picked = _other),
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),
          ElevatedButton(
            onPressed: picked == null || _saving
                ? null
                : () => _answer(picked == _other ? null : picked),
            child: const Text('Continue'),
          ),
          TextButton(
            onPressed: _saving ? null : () => _answer(null, skip: true),
            child: const Text('Skip this card'),
          ),
        ],
      ),
    );
  }
}

/// The new list has hardly anything of the saved one: nothing was saved or
/// added yet.
class _Different extends ConsumerWidget {
  const _Different(this.bank, this.run);

  final OfferBank bank;
  final OfferRun run;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final d = run.difference!;
    final same = d.sameAs;
    final cards = same == null
        ? null
        : loginCardsText(
            ref.watch(offerLoginCardsProvider).value?[same] ?? const [],
            ref.watch(offerWalletProvider),
          );
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 16, 16, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: ListView(
              children: [
                Text(
                  same == null
                      ? 'This list looks different'
                      : 'You already have this login',
                  style: AppText.titleLg(),
                ),
                const SizedBox(height: 12),
                Text(
                  same != null
                      ? 'It has the same offers as '
                            '${cards == null ? 'your other login' : 'the login for $cards'}.'
                      : d.still == null
                      ? 'None of the cards from your last sync are on it.'
                      : d.still == 0
                      ? 'None of your ${d.saved} saved offers are the same.'
                      : 'Only ${d.still} of your ${d.saved} saved offers are '
                            'the same.',
                  style: AppText.bodyMd(),
                ),
                const SizedBox(height: 12),
                Text(
                  same != null
                      ? 'To add another one, sign in with a different '
                            '${bank.label} username.'
                      : 'You may have signed in with another ${bank.label} '
                            'login, or ${bank.label} changed its site. Nothing '
                            'has been changed or added yet.',
                  style: AppText.bodyMd(color: AppColors.mutedFg),
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),
          ElevatedButton(
            onPressed: () => run.useNewList(false),
            child: Text(same == null ? 'Keep my saved offers' : 'OK'),
          ),
          TextButton(
            onPressed: () => run.useNewList(true),
            child: Text(same == null ? 'Use the new list' : 'Add it anyway'),
          ),
        ],
      ),
    );
  }
}

/// For a bank that doesn't say which cards its offers are for.
class _WhichCards extends ConsumerStatefulWidget {
  const _WhichCards(this.bank, this.run);

  final OfferBank bank;
  final OfferRun run;

  @override
  ConsumerState<_WhichCards> createState() => _WhichCardsState();
}

class _WhichCardsState extends ConsumerState<_WhichCards> {
  late final _picked = {...widget.run.chosenBefore};
  bool _saving = false;

  Future<void> _answer(Set<String> cards) async {
    if (_saving) return;
    setState(() => _saving = true);
    await widget.run.choose(cards);
  }

  @override
  Widget build(BuildContext context) {
    final wallet = ref.watch(offerWalletProvider);
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 16, 16, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: ListView(
              children: [
                Text(
                  'Which cards are on this login?',
                  style: AppText.titleLg(),
                ),
                const SizedBox(height: 8),
                Text(
                  "${widget.bank.label} doesn't say which cards its offers are "
                  'for. Pick every card you see after signing in.',
                  style: AppText.bodyMd(color: AppColors.mutedFg),
                ),
                const SizedBox(height: 16),
                for (final c in widget.run.cardsToChoose)
                  _Choice(
                    name: c.name,
                    under: c.lastFour == null ? null : '•••• ${c.lastFour}',
                    card: wallet[c.id],
                    many: true,
                    selected: _picked.contains(c.id),
                    onTap: () => setState(
                      () => _picked.remove(c.id) || _picked.add(c.id),
                    ),
                  ),
              ],
            ),
          ),
          const SizedBox(height: 12),
          ElevatedButton(
            onPressed: _picked.isEmpty || _saving
                ? null
                : () => _answer(_picked),
            child: const Text('Continue'),
          ),
          TextButton(
            onPressed: _saving ? null : () => _answer(const {}),
            child: const Text('None of these'),
          ),
        ],
      ),
    );
  }
}

class _Choice extends StatelessWidget {
  const _Choice({
    required this.name,
    required this.selected,
    required this.onTap,
    this.under,
    this.card,
    this.many = false,
  });

  /// More than one can be picked.
  final bool many;

  final String name;
  final String? under;
  final CardSummary? card;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(bottom: 8),
    child: Semantics(
      inMutuallyExclusiveGroup: !many,
      checked: selected,
      child: OfferBox(
        onTap: onTap,
        border: selected ? AppColors.primary : null,
        child: Row(
          children: [
            if (card case final card?)
              CardArtThumb(card: card)
            else
              const SizedBox(
                width: 44,
                child: Icon(LucideIcons.creditCard, size: 20),
              ),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    name,
                    style: AppText.bodyMd().copyWith(
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                  if (under != null) Text(under!, style: AppText.monoXs()),
                ],
              ),
            ),
            Icon(
              many
                  ? selected
                        ? LucideIcons.squareCheck
                        : LucideIcons.square
                  : selected
                  ? LucideIcons.circleDot
                  : LucideIcons.circle,
              size: 20,
              color: selected ? AppColors.primary : AppColors.mutedFg,
            ),
          ],
        ),
      ),
    ),
  );
}

class _Adding extends ConsumerWidget {
  const _Adding(this.run);

  final OfferRun run;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final wallet = ref.watch(offerWalletProvider);
    final many = run.cards.length > 1;
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 34, 16, 20),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: ListView(
              children: [
                Text('Adding your offers', style: AppText.displayLg()),
                const SizedBox(height: 6),
                Text(
                  run.offline
                      ? _offlineText
                      : 'This can take a few minutes. $_keepOpenText',
                  style: AppText.bodyMd(
                    color: run.offline ? AppColors.amber : AppColors.mutedFg,
                  ),
                ),
                const SizedBox(height: 24),
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        '${run.added} of ${run.total}',
                        style: AppText.titleMd(),
                      ),
                    ),
                    if (many)
                      Text(
                        'Card ${run.current + 1} of ${run.cards.length}',
                        style: AppText.bodySm(),
                      ),
                  ],
                ),
                const SizedBox(height: 8),
                _Bar(run.added, run.total),
                const SizedBox(height: 20),
                if (many)
                  for (final (i, c) in run.cards.indexed)
                    _CardProgress(
                      c,
                      card: wallet[c.walletCardId],
                      current: i == run.current,
                    ),
              ],
            ),
          ),
          const SizedBox(height: 12),
          OutlinedButton(
            onPressed: run.stopping ? null : run.stop,
            child: Text(run.stopping ? 'Stopping…' : 'Stop'),
          ),
          const SizedBox(height: 8),
          Text(
            'Offers already added stay added',
            textAlign: TextAlign.center,
            style: AppText.bodySm(),
          ),
        ],
      ),
    );
  }
}

class _Bar extends StatelessWidget {
  const _Bar(this.done, this.total);

  final int done;
  final int total;

  @override
  Widget build(BuildContext context) => LinearProgressIndicator(
    value: total == 0 ? 0 : done / total,
    minHeight: 8,
    borderRadius: BorderRadius.circular(kRadiusPill),
    color: AppColors.primary,
    backgroundColor: AppColors.secondary,
  );
}

class _CardProgress extends StatelessWidget {
  const _CardProgress(this.progress, {this.card, required this.current});

  final OfferCardProgress progress;
  final CardSummary? card;
  final bool current;

  @override
  Widget build(BuildContext context) {
    final p = progress;
    final waiting = !p.done && !current;
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Opacity(
        opacity: waiting ? 0.55 : 1,
        child: OfferBox(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  if (card case final card?) ...[
                    CardArtThumb(card: card),
                    const SizedBox(width: 12),
                  ],
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          card?.displayName ?? p.label,
                          style: AppText.bodyMd().copyWith(
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                        Text(
                          p.total == 0
                              ? 'Nothing to add'
                              : p.done
                              ? '${p.added} added'
                              : waiting
                              ? 'Waiting'
                              : '${p.added} of ${p.total}',
                          style: AppText.bodySm(),
                        ),
                      ],
                    ),
                  ),
                  if (p.done)
                    const Icon(
                      LucideIcons.check,
                      size: 20,
                      color: AppColors.green,
                    ),
                ],
              ),
              if (!p.done && current) ...[
                const SizedBox(height: 10),
                _Bar(p.added, p.total),
              ],
            ],
          ),
        ),
      ),
    );
  }
}

class _Result extends ConsumerWidget {
  const _Result({
    required this.bank,
    required this.result,
    required this.onAgain,
  });

  final OfferBank bank;
  final OfferRunResult result;
  final VoidCallback onAgain;

  void _seeOffers(BuildContext context) => Navigator.of(context)
      .pushReplacement(
        MaterialPageRoute<void>(builder: (_) => OfferBankPage(bank)),
      );

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final m = syncMessage(bank, result);
    final failed = result.failed;
    final action = m.action;
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 24, 16, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: ListView(
              children: [
                const SizedBox(height: 46),
                Center(
                  child: Container(
                    width: 64,
                    height: 64,
                    decoration: BoxDecoration(
                      color: m.tone == OfferTone.warn
                          ? AppColors.amberBg
                          : AppColors.offerBg,
                      shape: BoxShape.circle,
                    ),
                    child: Icon(m.icon, size: 32, color: toneColor(m.tone)),
                  ),
                ),
                const SizedBox(height: 18),
                Text(
                  m.title,
                  textAlign: TextAlign.center,
                  style: AppText.displayLg(),
                ),
                if (m.body case final body?) ...[
                  const SizedBox(height: 8),
                  Text(
                    body,
                    textAlign: TextAlign.center,
                    style: AppText.bodyMd(color: AppColors.mutedFg),
                  ),
                ],
                const SizedBox(height: 30),
                if (failed.isNotEmpty) ...[
                  OfferBox(
                    onTap: () => _showFailed(context, failed),
                    child: Row(
                      children: [
                        const Icon(
                          LucideIcons.triangleAlert,
                          size: 18,
                          color: AppColors.amber,
                        ),
                        const SizedBox(width: 12),
                        Expanded(
                          child: Text(
                            failedTitle(failed),
                            style: AppText.bodyMd(),
                          ),
                        ),
                        Text(
                          'See which',
                          style: AppText.bodyMd(color: AppColors.primary)
                              .copyWith(fontWeight: FontWeight.w600),
                        ),
                      ],
                    ),
                  ),
                  const SizedBox(height: 10),
                ],
                if (result.ready > 0 && action == OfferAction.seeOffers) ...[
                  const WeeklyReminder(),
                  OfferCardsLeftOver(bank, replace: true),
                ],
              ],
            ),
          ),
          const SizedBox(height: 12),
          if (action != null)
            ElevatedButton(
              onPressed: action == OfferAction.seeOffers
                  ? () => _seeOffers(context)
                  : onAgain,
              child: Text(action.label),
            ),
          if (result.outcome == OfferSyncOutcome.unreadable)
            const _SendReport(),
          TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('Done'),
          ),
        ],
      ),
    );
  }

  void _showFailed(BuildContext context, List<FailedOffer> failed) =>
      showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        backgroundColor: AppColors.sheet,
        showDragHandle: true,
        builder: (context) => SafeArea(
          child: ConstrainedBox(
            constraints: BoxConstraints(
              maxHeight: MediaQuery.sizeOf(context).height * 0.7,
            ),
            child: ListView(
              shrinkWrap: true,
              padding: const EdgeInsets.fromLTRB(20, 0, 20, 20),
              children: [
                Text(failedTitle(failed), style: AppText.titleLg()),
                const SizedBox(height: 4),
                Text(
                  "We'll try them again at the next sync.",
                  style: AppText.bodySm(),
                ),
                const SizedBox(height: 12),
                for (final o in failed)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 8),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(o.offer.store, style: AppText.titleMd()),
                        Text(o.offer.rewardText, style: AppText.bodySm()),
                        if (failedText(o) case final text?)
                          Text(text, style: AppText.bodySm()),
                      ],
                    ),
                  ),
              ],
            ),
          ),
        ),
      );
}

class _SendReport extends ConsumerStatefulWidget {
  const _SendReport();

  @override
  ConsumerState<_SendReport> createState() => _SendReportState();
}

class _SendReportState extends ConsumerState<_SendReport> {
  bool _sent = false;

  @override
  Widget build(BuildContext context) => TextButton(
    onPressed: _sent
        ? null
        : () {
            setState(() => _sent = true);
            ref.read(offerSyncProvider.notifier).sendReport();
          },
    child: Text(_sent ? 'Report sent. Thank you' : 'Send report'),
  );
}

/// "Weekly reminder to sync", off until switched on.
class WeeklyReminder extends StatefulWidget {
  const WeeklyReminder({super.key});

  @override
  State<WeeklyReminder> createState() => _WeeklyReminderState();
}

class _WeeklyReminderState extends State<WeeklyReminder> {
  bool _on = false;

  @override
  void initState() {
    super.initState();
    OfferNotifications.instance.hasWeekly().then((on) {
      if (mounted) setState(() => _on = on);
    });
  }

  Future<void> _set(bool on) async {
    final messenger = ScaffoldMessenger.of(context);
    setState(() => _on = on);
    final ok = await OfferNotifications.instance.setWeekly(on);
    if (ok) return;
    if (mounted) setState(() => _on = !on);
    messenger.showSnackBar(
      const SnackBar(
        content: Text('Allow notifications in Settings to get reminders.'),
      ),
    );
  }

  @override
  Widget build(BuildContext context) => OfferBox(
    child: MergeSemantics(
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'Weekly reminder to sync',
                  style: AppText.bodyMd().copyWith(fontWeight: FontWeight.w600),
                ),
                Text('Picks up new offers', style: AppText.bodySm()),
              ],
            ),
          ),
          Switch.adaptive(value: _on, onChanged: _set),
        ],
      ),
    ),
  );
}
