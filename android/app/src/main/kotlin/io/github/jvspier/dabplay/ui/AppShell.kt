/** The slideshow on the whole screen: the current slide shown whole (never cropped), else the station logo. Tap anywhere to close. */
@Composable
private fun FullscreenSlide(e: EngineState, onClose: () -> Unit) {
    val st = e.current
    val bmp = rememberSlide(e.slide, st?.key)
    Box(Modifier.fillMaxSize().background(Color.Black).pressable(onClose), contentAlignment = Alignment.Center) {
        Crossfade(bmp, animationSpec = tween(300), label = "fullSlide") { b ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (b != null) Image(b, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                else if (st != null) StationLogo(st.label, st.key, 240.dp, radius = 36.dp)
            }
        }
    }
}
