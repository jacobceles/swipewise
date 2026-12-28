import 'package:material_ui/material_ui.dart';
import 'package:google_fonts/google_fonts.dart';

/// The app's one colour source: the `wireframe.pen` variables, one for one
/// (named by intent, `--muted-foreground` → [mutedFg]), including the
/// onboarding's `ob-*` accents. Single dark theme; no light mode.
///
/// A value not drawn in the wireframe is marked as such. Change a design
/// colour in the wireframe first, then here.
class AppColors {
  AppColors._();

  static const background = Color(0xFF111111); // --background
  static const foreground = Color(0xFFFFFFFF); // --foreground
  static const card = Color(0xFF1A1A1A); // --card, --popover
  static const primary = Color(0xFFFF8400); // --primary
  static const onPrimary = Color(0xFF111111); // --primary-foreground
  static const secondary = Color(0xFF2E2E2E); // --secondary, --muted
  static const mutedFg = Color(0xFF8E8E93); // --muted-foreground
  static const accent = Color(0xFF1C1C1E); // --accent
  static const accentFg = Color(0xFFF2F3F0); // --accent-foreground
  static const border = Color(0xFF2A2A2A); // --border, --input
  static const ring = Color(0xFF666666); // --ring
  static const sheet = Color(0xFF1C1C1E); // --sheet
  static const overlay = Color(0x66000000); // --overlay

  static const green = Color(0xFF34C759); // --green
  static const greenBg = Color(0xFF0A3A1A); // --green-bg
  static const amber = Color(0xFFFF9500); // --amber
  static const amberBg = Color(0xFF3A2A0A); // --amber-bg
  static const red = Color(0xFFFF3B30); // --red, --destructive
  static const redBg = Color(0xFF3A0A0A); // --red-bg

  // Onboarding accents (`ob-*`).
  static const obFlame = Color(0xFFFF5A36);
  static const obGold = Color(0xFFFFC145);
  static const obViolet = Color(0xFF8B6CFF);
  static const obPink = Color(0xFFFF5FA2);
  static const obTeal = Color(0xFF22D3B4);
  static const obSky = Color(0xFF4DA8FF);
  static const obMint = Color(0xFF3EE08F);
  static const obInkSun = Color(0xFF33170A);
  static const obInkViolet = Color(0xFF1E1440);
  static const obInkTeal = Color(0xFF0A2A2C);
  static const obInkNight = Color(0xFF121538);
  static const obInkMint = Color(0xFF0B2A1C);
  static const obGlass = Color(0x14FFFFFF);
  static const obGlassStrong = Color(0x29FFFFFF);
  static const obCardFlexA = Color(0xFF2E6BFF);
  static const obCardFlexB = Color(0xFF7A4DFF);
  static const obCardSapphireA = Color(0xFF0C2A63);
  static const obCardSapphireB = Color(0xFF2C83D6);
  static const obGlowPrimary = Color(0x59FF8400);
  static const obShadow = Color(0x9E000000);

  // Not in the wireframe.

  /// Bank-logo tile background. Sophtron's institution logos vary in style
  /// and the dark `secondary` tile made dark-on-transparent logos look
  /// shadowed/illegible — this light tile reads cleanly for any of them.
  /// Used everywhere a real bank logo image renders in a circular/rounded
  /// avatar (institution picker, popular banks grid, BankStepHeader).
  static const bankLogoTile = Color(0xFFF0F0F0);

  /// The floating tab bar: [card] at 80 %, and its shadow.
  static const tabBar = Color(0xCC1A1A1A);
  static const tabBarShadow = Color(0x4D000000);

  /// Bank offers: text and icon, and the box behind them.
  static const offer = Color(0xFF5EEAD4);
  static const offerBg = Color(0xFF134E4A);
  static const offerBorder = Color(0xFF1F6B64);

  /// The offer's box on a store's page, and quiet text in it.
  static const offerSurface = Color(0xFF0F2B29);
  static const offerMuted = Color(0xFFC4DEDB);

  /// "Card identified" toast (identify-card sheet): a green toast of its own,
  /// softer than [green] / [greenBg].
  static const successToastIcon = Color(0xFF6FCF97);
  static const successToastBg = Color(0xFF1A3D2A);
  static const successToastBorder = Color(0x803E7A57);
  static const successToastBody = Color(0xCCFFFFFF); // [foreground] at 80 %

  /// [primary] at 8 % and 25 %: the "identify this card" banner.
  static const primaryTint = Color(0x14FF8400);
  static const primaryTintBorder = Color(0x40FF8400);

  /// Category icon tiles (`colorsForCategory`): icon colour and tile
  /// background per spend category.
  static const catDining = Color(0xFFFF9F60);
  static const catDiningBg = Color(0xFF3E2723);
  static const catCoffee = Color(0xFFD7CCC8);
  static const catCoffeeBg = Color(0xFF4E342E);
  static const catGrocery = Color(0xFF4ADE80);
  static const catGroceryBg = Color(0xFF064E3B);
  static const catWholesale = Color(0xFF2DD4BF);
  static const catWholesaleBg = Color(0xFF134E4A);
  static const catGas = Color(0xFFFB923C);
  static const catGasBg = Color(0xFF431407);
  static const catShopping = Color(0xFF60A5FA);
  static const catShoppingBg = Color(0xFF1E3A8A);
  static const catTravel = Color(0xFF818CF8);
  static const catTravelBg = Color(0xFF312E81);
  static const catTransit = Color(0xFFA78BFA);
  static const catTransitBg = Color(0xFF4C1D95);
  static const catEntertainment = Color(0xFFF87171);
  static const catEntertainmentBg = Color(0xFF7F1D1D);
  static const catHealth = Color(0xFFF472B6);
  static const catHealthBg = Color(0xFF831843);
  static const catFitness = Color(0xFFA3E635);
  static const catFitnessBg = Color(0xFF365314);
  static const catServices = Color(0xFF94A3B8);
  static const catServicesBg = Color(0xFF1E293B);
  static const catOther = Color(0xFFA1A1AA);
  static const catOtherBg = Color(0xFF27272A);

  /// Card-art fallbacks, by issuer/product, when a card has no image.
  /// Sapphire is the wireframe's `ob-card-sapphire-*`.
  static const cardArtPlatinum = [Color(0xFF1E293B), Color(0xFF475569)];
  static const cardArtSapphire = [obCardSapphireA, obCardSapphireB];
  static const cardArtGold = [Color(0xFF92400E), Color(0xFFD97706)];
  static const cardArtVenture = [Color(0xFF7F1D1D), Color(0xFFDC2626)];
  static const cardArtDiscover = [Color(0xFFC2410C), Color(0xFFFB923C)];
  static const cardArtFreedom = [Color(0xFF2563EB), Color(0xFF60A5FA)];
  static const cardArtCostco = [Color(0xFFEA580C), Color(0xFFF97316)];
}

const double kRadiusXs = 6;
const double kRadiusS = 10;
const double kRadiusM = 16;
const double kRadiusPill = 999;

/// Display / type ramp. Inter for prose and labels, JetBrains Mono for money
/// and timestamps. Helpers wrap `GoogleFonts` so callers don't sprinkle
/// `GoogleFonts.inter(...)` across the codebase - they reach in via
/// `AppText.titleMd` etc.
class AppText {
  AppText._();

  static TextStyle displayLg({Color? color}) => GoogleFonts.inter(
    fontSize: 32,
    fontWeight: FontWeight.w700,
    color: color ?? AppColors.foreground,
    height: 1.15,
  );

  static TextStyle titleLg({Color? color}) => GoogleFonts.inter(
    fontSize: 20,
    fontWeight: FontWeight.w600,
    color: color ?? AppColors.foreground,
    height: 1.2,
  );

  static TextStyle titleMd({Color? color}) => GoogleFonts.inter(
    fontSize: 16,
    fontWeight: FontWeight.w600,
    color: color ?? AppColors.foreground,
    height: 1.25,
  );

  static TextStyle bodyMd({Color? color}) => GoogleFonts.inter(
    fontSize: 14,
    fontWeight: FontWeight.w400,
    color: color ?? AppColors.foreground,
    height: 1.4,
  );

  static TextStyle bodySm({Color? color}) => GoogleFonts.inter(
    fontSize: 12,
    fontWeight: FontWeight.w400,
    color: color ?? AppColors.mutedFg,
    height: 1.35,
  );

  static TextStyle labelSm({Color? color}) => GoogleFonts.inter(
    fontSize: 11,
    fontWeight: FontWeight.w600,
    color: color ?? AppColors.mutedFg,
    height: 1.2,
    letterSpacing: 0.4,
  );

  static TextStyle monoLg({Color? color}) => GoogleFonts.jetBrainsMono(
    fontSize: 24,
    fontWeight: FontWeight.w500,
    color: color ?? AppColors.foreground,
    height: 1.15,
  );

  static TextStyle monoMd({Color? color}) => GoogleFonts.jetBrainsMono(
    fontSize: 14,
    fontWeight: FontWeight.w500,
    color: color ?? AppColors.foreground,
    height: 1.2,
  );

  static TextStyle monoXs({Color? color}) => GoogleFonts.jetBrainsMono(
    fontSize: 11,
    fontWeight: FontWeight.w500,
    color: color ?? AppColors.mutedFg,
    height: 1.2,
  );
}

ThemeData darkTheme() {
  final scheme = const ColorScheme(
    brightness: Brightness.dark,
    primary: AppColors.primary,
    onPrimary: AppColors.onPrimary,
    secondary: AppColors.secondary,
    onSecondary: AppColors.foreground,
    error: AppColors.red,
    onError: Colors.white,
    surface: AppColors.background,
    onSurface: AppColors.foreground,
    surfaceContainerHighest: AppColors.card,
    outline: AppColors.border,
  );

  final base = GoogleFonts.interTextTheme(
    ThemeData.dark().textTheme,
  ).apply(bodyColor: AppColors.foreground, displayColor: AppColors.foreground);

  return ThemeData(
    useMaterial3: true,
    brightness: Brightness.dark,
    colorScheme: scheme,
    scaffoldBackgroundColor: AppColors.background,
    canvasColor: AppColors.background,
    cardColor: AppColors.card,
    dividerColor: AppColors.border,
    appBarTheme: AppBarTheme(
      backgroundColor: AppColors.background,
      foregroundColor: AppColors.foreground,
      elevation: 0,
      scrolledUnderElevation: 0,
      centerTitle: false,
      titleTextStyle: AppText.titleLg(),
    ),
    cardTheme: CardThemeData(
      color: AppColors.card,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(kRadiusM),
      ),
      margin: EdgeInsets.zero,
    ),
    elevatedButtonTheme: ElevatedButtonThemeData(
      style: ElevatedButton.styleFrom(
        backgroundColor: AppColors.primary,
        foregroundColor: AppColors.onPrimary,
        elevation: 0,
        padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 14),
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(kRadiusM),
        ),
        textStyle: AppText.titleMd(color: AppColors.onPrimary),
      ),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        foregroundColor: AppColors.foreground,
        side: const BorderSide(color: AppColors.border),
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(kRadiusM),
        ),
      ),
    ),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(foregroundColor: AppColors.primary),
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: AppColors.secondary,
      contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
      border: OutlineInputBorder(
        borderRadius: BorderRadius.circular(kRadiusS),
        borderSide: BorderSide.none,
      ),
      enabledBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(kRadiusS),
        borderSide: BorderSide.none,
      ),
      focusedBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(kRadiusS),
        borderSide: const BorderSide(color: AppColors.primary, width: 1.5),
      ),
      hintStyle: AppText.bodyMd(color: AppColors.mutedFg),
    ),
    chipTheme: ChipThemeData(
      backgroundColor: AppColors.secondary,
      selectedColor: AppColors.primary,
      labelStyle: AppText.bodyMd(),
      secondaryLabelStyle: AppText.bodyMd(color: AppColors.onPrimary),
      side: BorderSide.none,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(kRadiusPill),
      ),
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
    ),
    listTileTheme: const ListTileThemeData(
      iconColor: AppColors.mutedFg,
      textColor: AppColors.foreground,
    ),
    dividerTheme: const DividerThemeData(
      color: AppColors.border,
      thickness: 1,
      space: 1,
    ),
    snackBarTheme: SnackBarThemeData(
      backgroundColor: AppColors.sheet,
      contentTextStyle: AppText.bodyMd(),
      behavior: SnackBarBehavior.floating,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(kRadiusS),
      ),
    ),
    bottomSheetTheme: const BottomSheetThemeData(
      backgroundColor: AppColors.sheet,
      surfaceTintColor: Colors.transparent,
      modalBackgroundColor: AppColors.sheet,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(kRadiusM)),
      ),
      showDragHandle: true,
    ),
    textTheme: base,
  );
}

/// The semantic colours by the names screens use (`palette.muted`), read
/// straight from [AppColors]; it holds no values of its own. A dark-only app
/// has nothing for a theme extension to switch.
class AppPalette {
  const AppPalette._();

  static AppPalette of(BuildContext context) => const AppPalette._();

  Color get muted => AppColors.mutedFg;
  Color get border => AppColors.border;
  Color get secondary => AppColors.secondary;
  Color get sheet => AppColors.sheet;
  Color get green => AppColors.green;
  Color get greenBg => AppColors.greenBg;
  Color get amber => AppColors.amber;
  Color get amberBg => AppColors.amberBg;
  Color get red => AppColors.red;
  Color get redBg => AppColors.redBg;
}
