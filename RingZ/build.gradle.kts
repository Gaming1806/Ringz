// use an integer for version numbers
version = 7  // bump since you're updating functionality

cloudstream {
    description = "Ringz App – Movies, Web Series & Anime"
    language    = "hi"
    authors     = listOf("Phisher98")

    /**
     * Status int:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 1

    tvTypes = listOf(
        "Movie",        // Hindi/Bollywood/Hollywood movies
        "TvSeries",     // Web series (batched download)
        "Anime",        // Anime series (batched download)
        "AnimeMovie",   // Anime movies
        "Cartoon"       // Cartoons
    )

    iconUrl = "https://rzflix.com/logo.png"

    isCrossPlatform = false
}