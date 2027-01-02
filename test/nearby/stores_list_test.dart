import 'dart:async';
import 'dart:io';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/brand_resolver.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/api/types.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/screens/widgets/nearby_stores_view.dart';
import 'package:swipewise/theme/app_theme.dart';
import 'package:swipewise/offers/offer_advice.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_providers.dart';
import 'package:swipewise/screens/offers/offer_widgets.dart';

import '../real_font.dart';
import '../offers/offer_samples.dart';
import '../support/offer_fakes.dart';

/// Measured on a Pixel (2026-12-22): the saved list was on the phone, but every
/// open waited 6-10 s for a new location before showing it.
void main() {
  setUpAll(() async {
    GoogleFonts.config.allowRuntimeFetching = false;
    await loadRealFont();
  });

  late _Android android;
  late _Search search;
  late _Repo repo;

  setUp(() {
    repo = _Repo();
    android = _Android();
    final original = GeolocatorPlatform.instance;
    GeolocatorPlatform.instance = android;
    addTearDown(() => GeolocatorPlatform.instance = original);
    search = _Search();
  });

  Future<ProviderContainer> open(
    WidgetTester tester, {
    Widget home = const Scaffold(
      body: SingleChildScrollView(child: NearbyStoresView()),
    ),
    bool gateDone = true,
    bool reliable = true,
    bool hasCards = true,
    List<OfferWithCards>? offers,
    List<CardSummary> wallet = const [],
  }) async {
    final container = ProviderContainer(
      overrides: [
        if (offers == null)
          ...noOffers
        else
          offerIndexProvider.overrideWithValue(OfferIndex(offers)),
        offerWalletProvider.overrideWithValue({
          for (final c in wallet) c.cardId: c,
        }),
        sessionProvider.overrideWithValue(
          Session.from(AuthState(isLoggedIn: true, userId: 'u')),
        ),
        nearbyEnabledProvider.overrideWith(_On.new),
        permissionGateCompleteProvider.overrideWith(() => _Gate(gateDone)),
        advisorViewProvider.overrideWith(_StoresView.new),
        categoryTilesProvider.overrideWith((_) async => []),
        brandTilesProvider.overrideWith((_) async => []),
        cardsProvider.overrideWith((_) async => [if (hasCards) _CardFake()]),
        nearbyRadiusProvider.overrideWith(_Radius.new),
        nearbyPlaceTypesProvider.overrideWith(_Types.new),
        cardPreferenceOrderProvider.overrideWith(_Order.new),
        currentCountryProvider.overrideWith((ref) async {
          await ref.watch(hereProvider.future);
          return 'CA';
        }),
        reliabilityGrantsProvider.overrideWith((_) async => reliable),
        mutedMerchantIdsProvider.overrideWith((_) async => <String>{}),
        dataRepositoryProvider.overrideWithValue(repo),
        tileCacheProvider.overrideWithValue(
          _Cache({
            1.0: ['Saved Store'],
            2.0: ['Other Store'],
            4.0: [],
            5.0: ['Walmart'],
            6.0: ['Costco'],
          }),
        ),
        merchantSearchProvider.overrideWithValue(search),
      ],
    );
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(theme: darkTheme(), home: home),
      ),
    );
    addTearDown(() async {
      await tester.pumpWidget(const SizedBox.shrink());
      container.dispose();
    });
    await settle(tester);
    return container;
  }

  void leaveAndReturn(WidgetTester tester) {
    for (final state in [
      AppLifecycleState.inactive,
      AppLifecycleState.hidden,
      AppLifecycleState.paused,
      AppLifecycleState.hidden,
      AppLifecycleState.inactive,
      AppLifecycleState.resumed,
    ]) {
      tester.binding.handleAppLifecycleStateChanged(state);
    }
  }

  final spinner = find.byType(CircularProgressIndicator);
  const recently = Duration(seconds: 30);

  void phoneSized(WidgetTester tester) {
    tester.view.physicalSize = const Size(360, 740);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
  }

  testWidgets('saved stores show while Android looks for a location', (
    tester,
  ) async {
    android.last = _at(1, age: recently);
    await open(tester);
    expect(find.text('Saved Store'), findsOneWidget);
    expect(spinner, findsNothing);
    expect(search.calls, 0, reason: 'a second paid search on every open');
  });

  testWidgets('cards are ranked for the country the user is in', (
    tester,
  ) async {
    android.last = _at(1, age: recently);
    await open(tester);
    expect(repo.categoryCountries, {'CA'});
    expect(repo.catchAllCountries, {'CA'});
  });

  for (final (name, category, line) in [
    // The saved store has no category: `other`, else the catch-all card.
    ('category', true, 'Lowest cost: Card · 0.5% after fees'),
    ('catch-all', false, 'Lowest cost: Card · 1.5% after fees'),
  ]) {
    testWidgets('a $name card that costs more than it earns is not best', (
      tester,
    ) async {
      phoneSized(tester);
      if (category) {
        repo.lookup = const BestCardLookup(
          byCategory: {
            RewardCategory.other: BestCardEntry(
              id: 'c',
              name: 'Card',
              rate: 2,
              category: RewardCategory.other,
              cost: 0.5,
            ),
          },
          byBrand: {},
        );
      }
      repo.catchAll = const CardPick(id: 'c', name: 'Card', rate: 1, cost: 1.5);
      android.last = _at(1, age: recently);
      await open(tester);
      expect(find.text(line), findsOneWidget);
      expect(find.textContaining('Best:'), findsNothing);
    });
  }

  testWidgets('a store bonus that costs more than it earns is no bonus', (
    tester,
  ) async {
    phoneSized(tester);
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    repo.lookup = const BestCardLookup(
      byCategory: {},
      byBrand: {
        'walmart': BestCardEntry(
          id: 'c',
          name: 'Card',
          rate: 2,
          category: RewardCategory.other,
          brand: 'walmart',
          cost: 0.5,
        ),
      },
    );
    android.last = _at(5, age: recently);
    await open(tester);
    expect(find.text('Lowest cost: Card · 0.5% after fees'), findsOneWidget);
  });

  for (final (cost, line) in [
    (0.0, 'No foreign fee: Card'),
    (null, 'Card · value unknown'),
  ]) {
    testWidgets('a card named without a rate reads "$line"', (tester) async {
      phoneSized(tester);
      repo.catchAll = CardPick(id: 'c', name: 'Card', rate: null, cost: cost);
      android.last = _at(1, age: recently);
      await open(tester);
      expect(find.text(line), findsOneWidget);
    });
  }

  testWidgets('a store that takes none of the cards names none', (
    tester,
  ) async {
    phoneSized(tester);
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    const refused = BestCardEntry(
      id: 'c',
      name: 'Card',
      rate: 2,
      category: RewardCategory.wholesale,
    );
    repo.lookup = const BestCardLookup(
      byCategory: {RewardCategory.wholesale: refused},
      byBrand: {},
      noCardByBrand: {'costco': 'Costco takes Mastercard only'},
    );
    repo.catchAll = const CardPick(id: 'c', name: 'Card', rate: 1);
    android.last = _at(6, age: recently);
    await open(tester);
    expect(find.text('Costco takes Mastercard only'), findsOneWidget);
    expect(find.textContaining('Best:'), findsNothing);
    // Nor its everyday card, when no card has a rule for the category.
    repo.lookup = BestCardLookup(
      byCategory: const {},
      byBrand: const {},
      noCardByBrand: repo.lookup.noCardByBrand,
    );
    await tester.pumpWidget(const SizedBox.shrink());
    await open(tester);
    expect(find.text('Costco takes Mastercard only'), findsOneWidget);
    expect(find.textContaining('Best:'), findsNothing);
  });

  testWidgets('an offer on several cards names the best one at the store', (
    tester,
  ) async {
    phoneSized(tester);
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    final cards = [sampleCard('a', 'Card A'), sampleCard('b', 'Card B')];
    repo.catchAll = const CardPick(
      id: 'c',
      name: 'Card',
      rate: 2,
      cardOrder: ['c', 'b', 'a'],
    );
    android.last = _at(5, age: recently);
    await open(
      tester,
      offers: [onCards(sampleOffer('Walmart'), cards)],
      wallet: cards,
    );
    expect(find.text('10% back on Card B'), findsOneWidget);
  });

  testWidgets('a store bonus of unknown value keeps its store', (tester) async {
    phoneSized(tester);
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    repo.lookup = const BestCardLookup(
      byCategory: {},
      byBrand: {
        'walmart': BestCardEntry(
          id: 'c',
          name: 'Card',
          rate: null,
          category: RewardCategory.other,
          brand: 'walmart',
        ),
      },
    );
    android.last = _at(5, age: recently);
    await open(tester);
    expect(find.text('Card · value unknown · walmart bonus'), findsOneWidget);
  });

  testWidgets('a card that still earns after its fee stays best', (
    tester,
  ) async {
    phoneSized(tester);
    repo.catchAll = const CardPick(id: 'c', name: 'Card', rate: 3);
    android.last = _at(1, age: recently);
    await open(tester);
    expect(find.text('Best: Card · 3%'), findsOneWidget);
  });

  testWidgets('the new location then corrects the list', (tester) async {
    android.last = _at(1, age: recently);
    await open(tester);
    android.live.complete(_at(2));
    await settle(tester);
    expect(find.text('Other Store'), findsOneWidget);
    expect(find.text('Saved Store'), findsNothing);
  });

  testWidgets('an old position is not used: the phone may be miles away', (
    tester,
  ) async {
    android.last = _at(1, age: savedStoresMaxAge + const Duration(seconds: 1));
    await open(tester);
    expect(find.text('Saved Store'), findsNothing);
    expect(spinner, findsOneWidget);
  });

  testWidgets('an area with no saved list waits, and is searched once', (
    tester,
  ) async {
    android.last = _at(3, age: recently);
    await open(tester);
    expect(spinner, findsOneWidget);
    expect(search.calls, 0);
    android.live.complete(_at(3));
    await settle(tester);
    expect(find.text('Found Store'), findsOneWidget);
    expect(search.calls, 1);
  });

  testWidgets('a saved area without stores is not "No stores found" yet', (
    tester,
  ) async {
    android.last = _at(4, age: recently);
    await open(tester);
    expect(find.text('No nearby stores found'), findsNothing);
    expect(spinner, findsOneWidget);
  });

  for (final (at, name, caption) in [
    (1.0, 'counts the saved stores', '1 within 5 mi'),
    (3.0, 'never says 0 before the search', 'within 5 mi'),
  ]) {
    testWidgets('while waiting the caption $name', (tester) async {
      android.last = _at(at, age: recently);
      // As on a launch: the list is empty until the permission gate is done.
      final container = await open(
        tester,
        home: const AdvisorScreen(),
        gateDone: false,
      );
      container.read(permissionGateCompleteProvider.notifier).markComplete();
      await settle(tester);
      expect(find.text(caption), findsOneWidget);
    });
  }

  testWidgets('a failed search says so and stops retrying', (tester) async {
    android.last = _at(1, age: recently);
    android.live.complete(_at(3));
    search.fails = true;
    await open(tester);
    for (var i = 0; i < 60; i++) {
      await tester.pump(const Duration(seconds: 1));
    }
    expect(search.calls, 3, reason: 'one try and two retries');
    expect(find.text('Retry'), findsOneWidget);
    expect(find.text('Saved Store'), findsNothing);
  });

  group('opened offline without a saved list', () {
    Future<ProviderContainer> openOffline(WidgetTester tester) async {
      android.live.complete(_at(3));
      search.fails = true;
      // As on a launch: the list is empty until the permission gate is done.
      final container = await open(
        tester,
        home: const AdvisorScreen(),
        gateDone: false,
      );
      container.read(permissionGateCompleteProvider.notifier).markComplete();
      for (var i = 0; i < 10; i++) {
        await tester.pump(const Duration(seconds: 1));
      }
      return container;
    }

    testWidgets('it says so, not that there are no stores', (tester) async {
      await openOffline(tester);
      expect(find.text('Could not load nearby stores'), findsOneWidget);
      expect(find.text('No nearby stores found'), findsNothing);
      expect(find.text('within 5 mi'), findsOneWidget, reason: 'not "0"');
    });

    testWidgets('Retry loads it, also after backing off', (tester) async {
      await openOffline(tester);
      search
        ..fails = false
        ..backsOff = true;
      await tester.tap(find.text('Retry'));
      await settle(tester);
      expect(find.text('Found Store'), findsOneWidget);
    });

    testWidgets('coming back to the app loads it', (tester) async {
      await openOffline(tester);
      search.fails = false;
      leaveAndReturn(tester);
      await settle(tester);
      expect(find.text('Found Store'), findsOneWidget);
    });
  });

  Future<void> pull(WidgetTester tester) async {
    await tester.fling(
      find.byType(RefreshIndicator),
      const Offset(0, 400),
      1000,
    );
    for (var i = 0; i < 12; i++) {
      await tester.pump(const Duration(milliseconds: 300));
    }
  }

  testWidgets('a failed pull keeps the list here, and says it is not new', (
    tester,
  ) async {
    phoneSized(tester);
    android.live.complete(_at(1));
    await open(tester, home: const AdvisorScreen());
    search.fails = true;
    await pull(tester);
    expect(find.text('Saved Store'), findsOneWidget);
    expect(find.text(_notNew), findsOneWidget);
    // A pull that works says nothing.
    await tester.pump(const Duration(seconds: 10));
    await tester.pumpAndSettle();
    search.fails = false;
    await pull(tester);
    expect(find.text('Found Store'), findsOneWidget);
    expect(find.text(_notNew), findsNothing);
  });

  testWidgets('offline in another city the old stores are gone', (
    tester,
  ) async {
    phoneSized(tester);
    android.live.complete(_at(2));
    await open(tester, home: const AdvisorScreen());
    expect(find.text('Other Store'), findsOneWidget);
    android.live = Completer()..complete(_at(3));
    search.fails = true;
    await pull(tester);
    expect(find.text('Other Store'), findsNothing);
    expect(find.text('Retry'), findsOneWidget);
    expect(find.text('within 5 mi'), findsOneWidget);
    expect(find.text(_notNew), findsNothing, reason: 'the card says it');
    // Nor does the search box find them.
    await tester.tap(find.byTooltip('Search'));
    await settle(tester);
    await tester.enterText(find.byType(TextField), 'other');
    await settle(tester);
    expect(find.text('Other Store'), findsNothing);
  });

  group('a list is for the place it was found for:', () {
    /// The Stores list at 1, then a pull on Categories at [to].
    Future<ProviderContainer> moveOnCategories(
      WidgetTester tester,
      double to, {
      double accuracy = 5,
    }) async {
      phoneSized(tester);
      android.live.complete(_at(1));
      final container = await open(tester, home: const AdvisorScreen());
      expect(find.text('Saved Store'), findsOneWidget);
      await tester.tap(find.text('Categories'));
      await settle(tester);
      android.live = Completer()..complete(_at(to, accuracy: accuracy));
      await pull(tester);
      expect(android.requests, 2);
      return container;
    }

    /// Never the old city's stores on the way, not for a frame.
    Future<void> openStores(WidgetTester tester) async {
      await tester.tap(find.text('Stores'));
      for (var i = 0; i < 10; i++) {
        await tester.pump(const Duration(milliseconds: 1));
        expect(find.text('Saved Store'), findsNothing);
      }
    }

    testWidgets('after a move Stores shows the list saved there', (
      tester,
    ) async {
      await moveOnCategories(tester, 2);
      await openStores(tester);
      expect(find.text('Other Store'), findsOneWidget);
      expect((android.requests, search.calls), (2, 0));
    });

    testWidgets('without one it searches there once, and only when shown', (
      tester,
    ) async {
      // Android's last-known position still says the old city.
      android.last = _at(1);
      await moveOnCategories(tester, 3);
      expect(search.calls, 0);
      final hold = search.hold = Completer<void>();
      await openStores(tester);
      expect(spinner, findsOneWidget);
      // The same place again, while that search runs.
      android.live = Completer()..complete(_at(3.0001));
      await tester.tap(find.text('Categories'));
      await settle(tester);
      await pull(tester);
      await openStores(tester);
      hold.complete();
      await settle(tester);
      expect(find.text('Found Store'), findsOneWidget);
      expect((android.requests, search.calls), (3, 1));
    });

    testWidgets('offline it says so, without asking for another location', (
      tester,
    ) async {
      await moveOnCategories(tester, 3);
      search.fails = true;
      await openStores(tester);
      for (var i = 0; i < 10; i++) {
        await tester.pump(const Duration(seconds: 1));
        expect(find.text('Saved Store'), findsNothing);
      }
      expect(find.text('Retry'), findsOneWidget);
      expect((android.requests, search.calls), (2, 3), reason: '2 retries');
      // A pull asks where the phone is now.
      android.live = Completer()..complete(_at(2));
      search.fails = false;
      await pull(tester);
      expect(android.requests, 3);
    });

    testWidgets('moving on during that search gives it up for the next place', (
      tester,
    ) async {
      final container = await moveOnCategories(tester, 3);
      final hold = search.hold = Completer<void>();
      await openStores(tester);
      android.live = Completer()..complete(_at(2));
      await container.read(locationServiceProvider).getOneShot();
      await settle(tester);
      expect(find.text('Other Store'), findsOneWidget);
      hold.complete();
      await settle(tester);
      expect(find.text('Other Store'), findsOneWidget);
      expect((android.requests, search.calls), (3, 1));
      // Coming back to the app then asks where the phone is, as always.
      container.invalidate(foundStoresProvider);
      await settle(tester);
      expect(android.requests, 4);
    });

    testWidgets('the search box finds the stores there', (tester) async {
      await moveOnCategories(tester, 2);
      await tester.tap(find.byTooltip('Search'));
      await settle(tester);
      await tester.enterText(find.byType(TextField), 'store');
      await settle(tester);
      expect(find.text('Other Store'), findsOneWidget);
      expect(find.text('Saved Store'), findsNothing);
      expect((android.requests, search.calls), (2, 0));
    });

    testWidgets('a move Android knows of counts too', (tester) async {
      android.live.complete(_at(1, age: const Duration(minutes: 9)));
      final container = await open(tester, home: const AdvisorScreen());
      expect(find.text('Saved Store'), findsOneWidget);
      // As at the end of a bank sync.
      await tester.pump(const Duration(seconds: 1));
      android.last = _at(2);
      container.read(walletGenerationProvider.notifier).bump();
      await settle(tester);
      expect(find.text('Other Store'), findsOneWidget);
      expect(find.text('Saved Store'), findsNothing);
      expect((android.requests, search.calls), (1, 0));
    });

    for (final (name, to, accuracy) in [
      ('a small move', 1.001, 5.0),
      ('a rough position nearby', 1.01, 1000.0),
    ]) {
      testWidgets('$name leaves it alone', (tester) async {
        await moveOnCategories(tester, to, accuracy: accuracy);
        await tester.tap(find.text('Stores'));
        await tester.pump();
        expect(find.text('Saved Store'), findsOneWidget);
        await settle(tester);
        expect(find.text('Saved Store'), findsOneWidget);
        expect((android.requests, search.calls), (2, 0));
      });
    }

    testWidgets('any fix of the app counts, with the list on screen', (
      tester,
    ) async {
      android.live.complete(_at(1));
      final container = await open(tester);
      android.live = Completer()..complete(_at(2));
      // As the registration of store alerts takes one.
      await container.read(locationServiceProvider).getOneShot(sharp: true);
      await settle(tester);
      expect(find.text('Other Store'), findsOneWidget);
      expect(find.text('Saved Store'), findsNothing);
      expect((android.requests, search.calls), (2, 0));
    });

    testWidgets('a fix during the wait for a location starts nothing', (
      tester,
    ) async {
      android.live.complete(_at(1));
      final container = await open(tester);
      final waiting = android.live = Completer();
      container.invalidate(foundStoresProvider);
      await settle(tester);
      android.live = Completer()..complete(_at(3));
      await container.read(locationServiceProvider).getOneShot();
      await settle(tester);
      expect(find.text('Saved Store'), findsNothing);
      expect(search.calls, 0);
      waiting.complete(_at(3));
      await settle(tester);
      expect(find.text('Found Store'), findsOneWidget);
      expect((android.requests, search.calls), (3, 1));
    });
  });

  testWidgets('a pull searches again though this place has a saved list', (
    tester,
  ) async {
    android.last = _at(1, age: recently);
    android.live.complete(_at(1));
    await open(tester, home: const AdvisorScreen());
    expect(find.text('Saved Store'), findsOneWidget);
    expect(search.calls, 0);
    await tester.fling(find.text('Saved Store'), const Offset(0, 400), 1000);
    for (var i = 0; i < 10; i++) {
      await tester.pump(const Duration(milliseconds: 300));
    }
    expect(find.text('Found Store'), findsOneWidget);
    expect(search.calls, 1);
  });

  testWidgets('a refresh during the wait still searches once', (tester) async {
    android.last = _at(1, age: recently);
    final container = await open(tester);
    container.invalidate(foundStoresProvider);
    await settle(tester);
    android.live.complete(_at(3));
    await settle(tester);
    expect(find.text('Found Store'), findsOneWidget);
    expect(search.calls, 1);
  });

  for (final (name, off) in [('switched off', true), ('not allowed', false)]) {
    testWidgets('location $name shows its card, never a saved list', (
      tester,
    ) async {
      android.last = _at(1);
      off ? android.on = false : android.permission = LocationPermission.denied;
      await open(tester);
      expect(find.text('Saved Store'), findsNothing);
      expect(
        find.text(off ? 'Location services off' : 'Allow location'),
        findsAtLeast(1),
      );
    });
  }

  testWidgets('a mute says so only when it was saved', (tester) async {
    android.live.complete(_at(1));
    await open(tester);
    Future<void> mute() async {
      await tester.tap(find.byTooltip('Mute alerts'));
      await settle(tester);
    }

    repo.saves = false;
    await mute();
    expect(find.text("Couldn't mute. Try again."), findsOneWidget);
    expect(find.textContaining('Alerts muted'), findsNothing);
    ScaffoldMessenger.of(tester.element(find.text('Saved Store')))
        .clearSnackBars();
    await settle(tester);
    repo.saves = true;
    await mute();
    expect(find.text('Alerts muted for Saved Store'), findsOneWidget);
  });

  group('back in the app', () {
    // On screen and drawn, not only laid out.
    Finder drawn(String text) => find.text(text).hitTestable();

    testWidgets('after a move, the old city never shows', (tester) async {
      android.live.complete(_at(1));
      final container = await open(tester);
      expect(drawn('Saved Store'), findsOneWidget);
      final reading = android.slowLast = Completer<Position?>();
      android.live = Completer();
      leaveAndReturn(tester);
      for (var i = 0; i < 10; i++) {
        await tester.pump(const Duration(milliseconds: 20));
        expect(drawn('Saved Store'), findsNothing);
        // Home's search and count read it here.
        expect(container.read(storesToShowProvider), isNull);
      }
      expect(spinner, findsNothing);
      reading.complete(_at(2));
      for (var i = 0; i < 10; i++) {
        await tester.pump(const Duration(milliseconds: 20));
        expect(drawn('Saved Store'), findsNothing);
      }
      expect(drawn('Other Store'), findsOneWidget);
    });

    testWidgets('without one, the list is there as soon as Android says so, '
        'with no spinner', (tester) async {
      android.live.complete(_at(1));
      await open(tester);
      final reading = android.slowLast = Completer<Position?>();
      // The new location itself takes seconds.
      android.live = Completer();
      leaveAndReturn(tester);
      await tester.pump();
      final place = tester.getRect(find.text('Saved Store'));
      reading.complete(_at(1, age: const Duration(minutes: 20)));
      for (var i = 0; i < 10; i++) {
        await tester.pump(const Duration(milliseconds: 20));
        expect(spinner, findsNothing);
      }
      expect(drawn('Saved Store'), findsOneWidget);
      expect(tester.getRect(find.text('Saved Store')), place);
      expect(search.calls, 0);
    });

    testWidgets('Android never says where: the list is back after 2 s', (
      tester,
    ) async {
      android.live.complete(_at(1));
      await open(tester);
      android.slowLast = Completer<Position?>();
      android.live = Completer();
      leaveAndReturn(tester);
      await tester.pump(const Duration(milliseconds: 1900));
      expect(drawn('Saved Store'), findsNothing);
      await tester.pump(const Duration(milliseconds: 200));
      await tester.pump();
      expect(drawn('Saved Store'), findsOneWidget);
    });

    testWidgets('a sync while the list is open hides nothing', (tester) async {
      android.live.complete(_at(1));
      final container = await open(tester);
      final reading = android.slowLast = Completer<Position?>();
      container.read(walletGenerationProvider.notifier).bump();
      await settle(tester);
      expect(drawn('Saved Store'), findsOneWidget);
      reading.complete(null);
    });
  });

  group('the reliability banner', () {
    final banner = find.text('Make store alerts reliable');

    testWidgets('shows for a missing grant, and says what it does', (
      tester,
    ) async {
      android.permission = LocationPermission.always;
      await open(tester, reliable: false);
      expect(banner, findsOneWidget);
      expect(
        find.textContaining(
          '"Alarms & reminders" lets alerts come on time (it sets no alarms).',
        ),
        findsOneWidget,
      );
    });

    testWidgets('stays away with every grant in place', (tester) async {
      android.permission = LocationPermission.always;
      await open(tester);
      expect(banner, findsNothing);
    });

    testWidgets('stays away without cards', (tester) async {
      android.permission = LocationPermission.always;
      await open(tester, reliable: false, hasCards: false);
      expect(banner, findsNothing);
    });

    for (final permission in [
      LocationPermission.denied,
      LocationPermission.deniedForever,
      LocationPermission.whileInUse,
    ]) {
      testWidgets('stays away with location ${permission.name}', (
        tester,
      ) async {
        android.permission = permission;
        await open(tester, reliable: false);
        expect(banner, findsNothing);
      });
    }

    testWidgets('waits until the location permission is known', (tester) async {
      final known = Completer<LocationPermission>();
      android.pending = known.future;
      await open(tester, reliable: false);
      expect(banner, findsNothing);
      known.complete(LocationPermission.always);
      await settle(tester);
      expect(banner, findsOneWidget);
    });
  });
}

const _notNew = "Couldn't refresh. Showing the saved stores.";

/// Providers settle over several microtask turns; the live fix stays pending.
Future<void> settle(WidgetTester tester) async {
  for (var i = 0; i < 10; i++) {
    await tester.pump(const Duration(milliseconds: 1));
  }
}

/// Android: the last-known position answers at once, [live] is still looking.
class _Android extends GeolocatorPlatform {
  bool on = true;
  LocationPermission permission = LocationPermission.whileInUse;
  Future<LocationPermission>? pending;
  Position? last;

  /// Holds the last-known position back until completed.
  Completer<Position?>? slowLast;
  // Lazy: made inside the test's fake clock, or its answer never arrives.
  late var live = Completer<Position>();

  @override
  Future<bool> isLocationServiceEnabled() async => on;

  @override
  Future<LocationPermission> checkPermission() async => pending ?? permission;

  @override
  Future<Position?> getLastKnownPosition({
    bool forceLocationManager = false,
  }) async => slowLast == null ? last : await slowLast!.future;

  @override
  Future<Position> getCurrentPosition({LocationSettings? locationSettings}) {
    requests++;
    return live.future;
  }

  int requests = 0;
}

Position _at(double lat, {Duration age = Duration.zero, double accuracy = 5}) =>
    Position(
      latitude: lat,
      longitude: 0,
      timestamp: DateTime.now().subtract(age),
      accuracy: accuracy,
      altitude: 0,
      altitudeAccuracy: 0,
      heading: 0,
      headingAccuracy: 0,
      speed: 0,
      speedAccuracy: 0,
    );

/// One saved store per latitude.
class _Cache extends TileCache {
  _Cache(this.saved);
  final Map<double, List<String>> saved;

  @override
  Future<NearbySearchResult?> read({
    required double lat,
    required double lng,
    String queryKey = '',
    bool allowDegraded = false,
  }) async => saved[lat] == null ? null : _result(saved[lat]!, lat);

  @override
  Future<NearbySearchResult?> readFallback({
    required double lat,
    required double lng,
    String queryKey = '',
    double maxDistanceM = 1000,
  }) async => null;

  @override
  Future<NearbySearchResult> write({
    required String userId,
    required double lat,
    required double lng,
    required NearbySearchResult result,
    String queryKey = '',
  }) async => result;
}

class _Search extends Fake implements MerchantSearchProvider {
  int calls = 0;
  bool fails = false;

  /// Holds the next search until completed.
  Completer<void>? hold;

  /// The circuit breaker is open: only an explicit retry closes it.
  bool backsOff = false;

  @override
  Future<void> resetCircuitBreaker() async => backsOff = false;

  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async {
    calls++;
    await hold?.future;
    if (fails || backsOff) throw Exception('offline');
    return _result(['Found Store'], lat);
  }
}

NearbySearchResult _result(List<String> names, double lat) =>
    NearbySearchResult(
      merchants: [
        for (final n in names)
          NearbyMerchant(id: n, name: n, lat: lat, lng: 0, distanceMi: 0),
      ],
      centerLat: lat,
      centerLng: 0,
      coveredM: 1000,
    );

class _Repo extends Fake implements DataRepository {
  /// What saving a mute answers: false for an account that left.
  bool saves = true;

  @override
  Future<bool> muteMerchant(String userId, String id, String name) async =>
      saves;

  @override
  Future<bool> unmuteMerchant(String userId, String id) async =>
      throw Exception('disk full');

  final categoryCountries = <String?>{};
  final catchAllCountries = <String?>{};
  BestCardLookup lookup = BestCardLookup.empty;
  CardPick? catchAll;

  @override
  BrandResolver loadBrandResolver() => BrandResolver.fromDefaultRegistry();

  @override
  Future<BestCardLookup> queryBestCardByCategory(
    String userId, {
    List<String> cardPreferenceOrder = const [],
    String? currentCountry,
  }) async {
    categoryCountries.add(currentCountry);
    return lookup;
  }

  @override
  Future<CardPick?> queryBestCatchAllCard(
    String userId, {
    List<String> cardPreferenceOrder = const [],
    String? currentCountry,
  }) async {
    catchAllCountries.add(currentCountry);
    return catchAll;
  }
}

class _CardFake extends Fake implements CardSummary {}

class _On extends NearbyEnabledNotifier {
  @override
  bool build() => true;
}

class _Gate extends PermissionGateCompleteNotifier {
  _Gate(this.done);
  final bool done;

  @override
  bool build() => done;
}

class _StoresView extends AdvisorViewNotifier {
  @override
  AdvisorView build() => AdvisorView.stores;
}

class _Radius extends NearbyRadiusNotifier {
  @override
  int build() => 5;
}

class _Types extends NearbyPlaceTypesNotifier {
  @override
  Set<String> build() => const {};
}

class _Order extends CardPreferenceOrderNotifier {
  @override
  Future<List<String>> build() async => const [];
}
