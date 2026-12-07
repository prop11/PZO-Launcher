package zombie.iso;

// Stand-in with only what WorldMapVisited.hasFlags reads
public class IsoWorld {
    public static IsoWorld instance;
    public IsoMetaGrid metaGrid;

    public IsoMetaGrid getMetaGrid() {
        return metaGrid;
    }
}
