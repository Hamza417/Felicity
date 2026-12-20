package app.simple.felicity.ui.panels

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.fragment.app.viewModels
import androidx.recyclerview.widget.GridLayoutManager
import app.simple.felicity.R
import app.simple.felicity.adapters.ui.lists.AdapterPlayingQueue
import app.simple.felicity.callbacks.GeneralAdapterCallbacks
import app.simple.felicity.databinding.FragmentPlayingQueueBinding
import app.simple.felicity.databinding.HeaderPlayingQueueBinding
import app.simple.felicity.decorations.popups.PopupMenuItem
import app.simple.felicity.decorations.popups.SharedScrollViewPopup
import app.simple.felicity.decorations.views.AppHeader
import app.simple.felicity.dialogs.app.TotalTime.Companion.showTotalTime
import app.simple.felicity.dialogs.playlists.AddMultipleToPlaylistDialog.Companion.showAddMultipleToPlaylistDialog
import app.simple.felicity.dialogs.queue.QueueLabel.Companion.QueueLabelCallbacks
import app.simple.felicity.dialogs.queue.QueueLabel.Companion.openQueueLabel
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.engine.managers.PlaybackStateManager
import app.simple.felicity.extensions.fragments.BasePanelFragment
import app.simple.felicity.preferences.PlayerPreferences
import app.simple.felicity.preferences.QueueLabelPreferences
import app.simple.felicity.repository.managers.SelectionManager
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.shared.utils.TimeUtils.toDynamicTimeString
import app.simple.felicity.viewmodels.panels.PlayingQueueViewModel

class PlayingQueue : BasePanelFragment() {

    private lateinit var binding: FragmentPlayingQueueBinding
    private lateinit var headerBinding: HeaderPlayingQueueBinding

    private var adapterPlayingQueue: AdapterPlayingQueue? = null

    private var hasScrolledToInitialPosition = false
    private var REMAINING_DURATION: Long = 0L

    private val playingQueueViewModel: PlayingQueueViewModel by viewModels({ requireActivity() })

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentPlayingQueueBinding.inflate(inflater, container, false)
        headerBinding = HeaderPlayingQueueBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.recyclerView.requireAttachedMiniPlayer()
        binding.appHeader.setContentView(headerBinding.root)
        binding.appHeader.attachTo(binding.recyclerView, AppHeader.ScrollMode.HIDE_ON_SCROLL)
        binding.recyclerView.attachSlideFastScroller()

        /** Queue always shows as a single-column list; no grid switching. */
        binding.recyclerView.setupGridLayoutManager(1)

        updateQueueHeaderLabel()
        updateLockQueueButton()
        setupHeaderClicks()

        // Keep the header label in sync whenever the active queue slot changes.
        MediaPlaybackManager.activeQueueIdFlow.collectWhenStarted { queueId ->
            updateQueueHeaderLabel()
        }

        playingQueueViewModel.songs.collectWhenStarted { songs ->
            if (songs.isNotEmpty()) {
                updateQueueList(songs)
                setDurations()
                adapterPlayingQueue?.updateCurrentPosition(MediaPlaybackManager.getCurrentSongPosition())
            } else {
                // Queue was cleared (e.g. switched to an empty saved queue) —
                // reset the adapter so the list reflects the empty state.
                adapterPlayingQueue = null
                binding.recyclerView.adapter = null
                headerBinding.count.text = getString(R.string.x_songs, 0)
                headerBinding.hours.text = 0L.toDynamicTimeString()
            }
        }
    }

    override fun onDestroyView() {
        adapterPlayingQueue = null
        hasScrolledToInitialPosition = false
        super.onDestroyView()
    }

    private fun setupHeaderClicks() {
        headerBinding.currentQueue.setOnClickListener { anchorView ->
            hideMiniPlayer()

            val activeQueueId = MediaPlaybackManager.getActiveQueueId()
            val labels = mutableListOf<String>().apply {
                for (i in 0 until PlaybackStateManager.QUEUE_COUNT) {
                    add(QueueLabelPreferences.getDisplayLabel(i) { n ->
                        getString(R.string.current_queue, n)
                    })
                }
            }

            SharedScrollViewPopup(
                    container = requireContainerView(),
                    anchorView = anchorView,
                    menuItems = labels.map { label -> PopupMenuItem(title = label) },
                    onMenuItemClick = { clickedIndex ->
                        if (clickedIndex != activeQueueId) {
                            MediaPlaybackManager.switchToQueue(clickedIndex, requireContext())
                            // The header label updates automatically via
                            // activeQueueIdFlow, and the song list via
                            // songListFlow — both observed above.
                        }
                    },
                    onDismiss = {
                        showMiniPlayer()
                    },
            ).show()
        }

        headerBinding.renameQueue.setOnClickListener {
            val activeQueueId = MediaPlaybackManager.getActiveQueueId()
            childFragmentManager.openQueueLabel(QueueLabelPreferences.getDisplayLabel(activeQueueId) { n ->
                getString(R.string.current_queue, n)
            }).setOnQueueLabelChangedListener(object : QueueLabelCallbacks {
                override fun onQueueLabelChanged(label: String) {
                    QueueLabelPreferences.setLabel(activeQueueId, label)
                    updateQueueHeaderLabel()
                }
            })
        }

        headerBinding.createPlaylist.setOnClickListener {
            childFragmentManager.showAddMultipleToPlaylistDialog(MediaPlaybackManager.getSongs())
        }

        headerBinding.shuffle.setOnClickListener {
            shuffleMediaItems(MediaPlaybackManager.getSongs())
        }

        headerBinding.dragLock.setOnClickListener {
            val isLocked = PlayerPreferences.isQueueLocked()
            PlayerPreferences.setQueueLocked(!isLocked)
            updateLockQueueButton()
            adapterPlayingQueue?.setQueueLocked(!isLocked)
        }

        headerBinding.clearQueue.setOnClickListener {
            withSureDialog {
                if (it) {
                    MediaPlaybackManager.clearQueueExceptCurrent()
                }
            }
        }
    }

    /**
     * Updates the header label to show the name of the currently active queue.
     * When the user has assigned a custom label via [QueueLabelPreferences]
     * that name is shown; otherwise the default "Queue N" is used.
     */
    private fun updateQueueHeaderLabel() {
        val activeId = MediaPlaybackManager.getActiveQueueId()
        val label = QueueLabelPreferences.getDisplayLabel(activeId) { n ->
            getString(R.string.current_queue, n)
        }
        headerBinding.currentQueue.text = label
    }

    private fun updateLockQueueButton() {
        val isLocked = PlayerPreferences.isQueueLocked()
        if (isLocked) {
            headerBinding.dragLock.setUseAccentColor(true)
            headerBinding.dragLock.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_locked_16dp, 0, 0, 0)
        } else {
            headerBinding.dragLock.setUseAccentColor(false)
            headerBinding.dragLock.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_unlocked_16dp, 0, 0, 0)
        }
    }

    private fun updateQueueList(songs: List<Audio>) {
        if (adapterPlayingQueue == null) {
            adapterPlayingQueue = AdapterPlayingQueue(songs)

            adapterPlayingQueue?.setGeneralAdapterCallbacks(object : GeneralAdapterCallbacks {
                override fun onSongClicked(songs: MutableList<Audio>, position: Int, view: View) {
                    val clickedSong = songs[position]

                    // If we are in multi-select mode, just toggle and stop here.
                    if (SelectionManager.hasSelection) {
                        SelectionManager.toggle(clickedSong)
                        return
                    }

                    // If the user tapped a different song, play it and stop here.
                    if (MediaPlaybackManager.getCurrentSong()?.id != clickedSong.id) {
                        MediaPlaybackManager.updatePosition(position, forcePlay = true)
                        return
                    }

                    // If we reach this point, the user tapped the currently playing song.
                    // Decide where to navigate them.
                    val cameFromPlayer = requireArguments().getBoolean(FROM_PLAYER_KEY, false)

                    if (cameFromPlayer) {
                        goBack()
                    } else {
                        openDefaultPlayer()
                    }
                }

                override fun onSongLongClicked(audios: MutableList<Audio>, position: Int, imageView: ImageView?) {
                    openSongsMenu(audios, position, imageView)
                }
            })

            adapterPlayingQueue?.setOnItemSwipedCallback { position ->
                MediaPlaybackManager.removeQueueItemSilently(position)
            }

            adapterPlayingQueue?.setQueueLocked(PlayerPreferences.isQueueLocked())

            binding.recyclerView.adapter = adapterPlayingQueue
        } else {
            adapterPlayingQueue?.updateSongs(songs)
            if (binding.recyclerView.adapter == null) {
                binding.recyclerView.adapter = adapterPlayingQueue
            }
        }

        headerBinding.count.text = getString(R.string.x_songs, songs.size)
        headerBinding.hours.text = songs.sumOf { it.duration }.toDynamicTimeString()

        headerBinding.hours.setOnClickListener {
            childFragmentManager.showTotalTime(
                    totalTime = songs.sumOf { it.duration },
                    count = songs.size
            )
        }

        /**
         * Scroll to the currently playing song only on the initial load. Subsequent queue
         * changes (drag reorder, swipe-to-remove, song change) must NOT trigger a scroll
         * to avoid a feedback loop that floods the RecyclerView with continuous scroll events.
         */
        if (requireArguments().getBoolean(FIRST_LAUNCH_KEY, true)) {
            if (!hasScrolledToInitialPosition && binding.recyclerView.layoutManager is GridLayoutManager) {
                hasScrolledToInitialPosition = true
                val layoutManager = binding.recyclerView.layoutManager as GridLayoutManager
                val currentPosition = MediaPlaybackManager.getCurrentSongPosition()
                binding.recyclerView.post {
                    val firstVisible = layoutManager.findFirstVisibleItemPosition()
                    val lastVisible = layoutManager.findLastVisibleItemPosition()
                    if (currentPosition !in firstVisible..lastVisible) {
                        layoutManager.scrollToPositionWithOffset(
                                currentPosition,
                                binding.appHeader.height
                                        + resources.getDimensionPixelSize(R.dimen.padding_8)
                                        + binding.recyclerView.paddingTop
                        )
                        binding.recyclerView.scheduleLayoutAnimation()
                    }
                }
            }

            requireArguments().putBoolean(FIRST_LAUNCH_KEY, false)
        }
    }

    override fun onSeekChanged(seek: Long) {
        super.onSeekChanged(seek)
        updateCountDown(seek)
    }

    override fun onAudio(audio: Audio) {
        super.onAudio(audio)
        setDurations()
        adapterPlayingQueue?.updateCurrentPosition(MediaPlaybackManager.getCurrentSongPosition())
    }

    private fun setDurations() {
        REMAINING_DURATION = 0L

        playingQueueViewModel.songs.value.let { songs ->
            val currentIndex = MediaPlaybackManager.getCurrentSongPosition()
            for (i in currentIndex + 1 until songs.size) {
                REMAINING_DURATION += songs[i].duration
            }
        }
    }

    private fun updateCountDown(seek: Long) {
        val remainingTimeInCurrentSong = (MediaPlaybackManager.getDuration() - seek).coerceAtLeast(0)
        val totalRemainingTime = remainingTimeInCurrentSong + REMAINING_DURATION
        headerBinding.hours.text = totalRemainingTime.toDynamicTimeString()
    }

    companion object {
        const val TAG = "PlayingQueue"

        private const val FIRST_LAUNCH_KEY = "first_launch"
        private const val FROM_PLAYER_KEY = "from_player"

        fun newInstance(fromPlayer: Boolean = false): PlayingQueue {
            val args = Bundle()
            args.putBoolean(FROM_PLAYER_KEY, fromPlayer)
            val fragment = PlayingQueue()
            fragment.arguments = args
            return fragment
        }
    }
}