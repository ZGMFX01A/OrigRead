package me.ash.reader.infrastructure.backup.webdav

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ConfigurationChangeNotifierTest {
    private val changes = mutableListOf<String>()

    @After
    fun clearListener() = ConfigurationChangeNotifier.setListener(null)

    @Test
    fun deliversConfigurationChanges() {
        ConfigurationChangeNotifier.setListener { changes.add(it) }
        ConfigurationChangeNotifier.notifyChanged("pref:theme")
        assertEquals(listOf("pref:theme"), changes)
    }

    @Test
    fun nestedSuppressionUnwindsOnCancellation() = runTest {
        ConfigurationChangeNotifier.setListener { changes.add(it) }
        val cancellation = CancellationException("cancel restore")
        val caught = runCatching {
            ConfigurationChangeNotifier.suppressWhile {
                ConfigurationChangeNotifier.suppressBlockingWhile {
                    assertTrue(ConfigurationChangeNotifier.isSuppressed())
                    ConfigurationChangeNotifier.notifyChanged("inner")
                }
                yield()
                assertTrue(ConfigurationChangeNotifier.isSuppressed())
                ConfigurationChangeNotifier.suppressWhile {
                    ConfigurationChangeNotifier.notifyChanged("nested")
                    throw cancellation
                }
            }
        }.exceptionOrNull()
        assertSame(cancellation, caught)
        assertFalse(ConfigurationChangeNotifier.isSuppressed())
        ConfigurationChangeNotifier.notifyChanged("after")
        assertEquals(listOf("after"), changes)
    }
}
