package app.simple.felicity.engine.factories

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import app.simple.felicity.engine.extractors.AiffExtractor

@UnstableApi
class AppExtractorsFactory : ExtractorsFactory {

    private val defaultFactory = DefaultExtractorsFactory().apply {
        setConstantBitrateSeekingEnabled(true)
        setConstantBitrateSeekingAlwaysEnabled(true)
    }

    override fun createExtractors(): Array<Extractor> {
        return defaultFactory.createExtractors() + AiffExtractor()
    }

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        return defaultFactory.createExtractors(uri, responseHeaders) + AiffExtractor()
    }
}