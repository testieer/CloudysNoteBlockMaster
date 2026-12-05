package net.nayrus.noteblockmaster.sound;


import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.nayrus.noteblockmaster.block.AdvancedNoteBlock;
import net.nayrus.noteblockmaster.block.TuningCore;
import net.nayrus.noteblockmaster.network.NetworkUtil;
import net.nayrus.noteblockmaster.network.payload.ScheduleCoreSound;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.concurrent.*;

public class SubTickScheduler {

    public static final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(new SubtickThread());
    public static final HashMap<BlockPos, CoreSound> SUSTAINED_SOUNDS = new HashMap<>();
    public static final ConcurrentHashMap<BlockPos, ScheduledFuture<?>> PENDING_CORE_SOUNDS = new ConcurrentHashMap<>();
    public static final int RELEASE_STEPS = 24;
    public static final long RELEASE_STEP_MS = 25L;
    public static final RandomSource RANDOM = RandomSource.create();

    private static final double BLOCK_EVENT_PARTICLE_RANGE = 64.0D;
    private static final double LONG_DISTANCE_PARTICLE_RANGE = 512.0D;

    public static void delayedNoteBlockEvent(BlockState state, Level level, BlockPos pos, AdvancedInstrument instrument, float volume){
        executor.schedule(() -> {
            Runnable playNote = () -> {
                int i = AdvancedNoteBlock.getNoteValue(state);
                double x = pos.getX() + 0.5D;
                double y = pos.getY() + 1.2D;
                double z = pos.getZ() + 0.5D;
                float noteColor = (i - 2.0F) / 29.0F;

                if(level instanceof ServerLevel serverLevel) {
                    // Server block events already deliver the normal note particle to players
                    // within 64 blocks. Send only to more distant players to avoid duplicates.
                    sendLongDistanceNoteParticle(serverLevel, x, y, z, noteColor);
                } else {
                    // The nearby client receives the regular block event and spawns its particle locally.
                    level.addParticle(ParticleTypes.NOTE, x, y, z, noteColor, 0.0D, 0.0D);
                }

                if(instrument == AdvancedInstrument.HARP){
                    PianoSampleBank.Selection piano = PianoSampleBank.select(i);
                    level.playSound(
                            null,
                            pos,
                            piano.sound(),
                            SoundSource.RECORDS,
                            volume,
                            piano.pitch()
                    );
                }
                else {
                    level.playSound(
                            null,
                            pos,
                            instrument.getSoundEvent().value(),
                            SoundSource.RECORDS,
                            volume,
                            AdvancedNoteBlock.getPitchFromNote(i)
                    );
                }
            };

            // Level and sound operations must run on their owning game thread.
            if(level instanceof ServerLevel serverLevel) {
                serverLevel.getServer().execute(playNote);
            } else {
                Minecraft.getInstance().execute(playNote);
            }
        }, (long) state.getValue(AdvancedNoteBlock.SUBTICK) * AdvancedNoteBlock.SUBTICK_LENGTH, TimeUnit.MILLISECONDS);
    }

    private static void sendLongDistanceNoteParticle(ServerLevel level, double x, double y, double z, float noteColor) {
        double localRangeSquared = BLOCK_EVENT_PARTICLE_RANGE * BLOCK_EVENT_PARTICLE_RANGE;
        double maxRangeSquared = LONG_DISTANCE_PARTICLE_RANGE * LONG_DISTANCE_PARTICLE_RANGE;

        for(ServerPlayer player : level.players()) {
            double distanceSquared = player.distanceToSqr(x, y, z);
            if(distanceSquared <= localRangeSquared || distanceSquared > maxRangeSquared) continue;

            // longDistance=true uses Minecraft's extended 512-block particle packet range.
            // count=0 spawns one particle; xOffset carries the note particle's color value.
            level.sendParticles(
                    player,
                    ParticleTypes.NOTE,
                    true,
                    x, y, z,
                    0,
                    noteColor, 0.0D, 0.0D,
                    1.0D
            );
        }
    }

    public static void delayedCoredNoteBlockEvent(BlockState anb, BlockState core, Level level, BlockPos pos, AdvancedInstrument instrument){
        if(!(level instanceof ServerLevel serverLevel)) return;
        NetworkUtil.broadcastCoreSound(serverLevel, ScheduleCoreSound.of(
                pos,
                TuningCore.getSustain(core),
                AdvancedNoteBlock.getNoteValue(anb),
                (TuningCore.getVolume(core) / 20.0F),
                instrument, TuningCore.isMixing(core),
                anb.getValue(AdvancedNoteBlock.SUBTICK)));
    }

    @OnlyIn(Dist.CLIENT)
    public static void delayedCoredNoteBlockEvent(
            BlockPos pos,
            int sustainIndex,
            int noteVal,
            float volume,
            AdvancedInstrument instrument,
            boolean noDecay,
            int delay
    ){
        CoreSound instance;
        if(instrument == AdvancedInstrument.HARP){
            PianoSampleBank.Selection piano = PianoSampleBank.select(noteVal);
            instance = new CoreSound(
                    piano.sound(), SoundSource.RECORDS, volume, noteVal,
                    RandomSource.create(RANDOM.nextLong()), pos,
                    Math.max(instrument.getSustainTime(sustainIndex), 2500), noDecay, piano.pitch());
        }
        else {
            instance = new CoreSound(
                    instrument.getSustainedEvent(sustainIndex), SoundSource.RECORDS, volume, noteVal,
                    RandomSource.create(RANDOM.nextLong()), pos, instrument.getSustainTime(sustainIndex), noDecay);
        }

        BlockPos immutablePos = pos.immutable();
        ScheduledFuture<?> future = executor.schedule(() -> Minecraft.getInstance().execute(() -> {
                    PENDING_CORE_SOUNDS.remove(immutablePos);
                    playSustainingSound(instance);
                }),
                (long) delay * AdvancedNoteBlock.SUBTICK_LENGTH, TimeUnit.MILLISECONDS);

        ScheduledFuture<?> previous = PENDING_CORE_SOUNDS.put(immutablePos, future);
        if(previous != null) previous.cancel(false);
    }

    @OnlyIn(Dist.CLIENT)
    public static void playSustainingSound(CoreSound sound) {
        playbackStop(sound.getImmutablePos());
        Minecraft.getInstance().getSoundManager().play(sound);
    }

    @OnlyIn(Dist.CLIENT)
    public static void stopCoreSound(BlockPos pos) {
        BlockPos immutablePos = pos.immutable();
        ScheduledFuture<?> pending = PENDING_CORE_SOUNDS.remove(immutablePos);
        if(pending != null) pending.cancel(false);

        CoreSound sound = SUSTAINED_SOUNDS.get(immutablePos);
        if(sound == null) return;

        float startVolume = sound.getVolume();
        for(int step = 1; step <= RELEASE_STEPS; step++) {
            final int releaseStep = step;
            executor.schedule(() -> Minecraft.getInstance().execute(() -> {
                CoreSound current = SUSTAINED_SOUNDS.get(immutablePos);
                if(current != sound) return;

                if(sound.getChannel() != null && !sound.getChannel().stopped()) {
                    float factor = 1.0F - (releaseStep / (float) RELEASE_STEPS);
                    sound.getChannel().setVolume(startVolume * factor);
                }

                if(releaseStep == RELEASE_STEPS) playbackStop(immutablePos);
            }), step * RELEASE_STEP_MS, TimeUnit.MILLISECONDS);
        }
    }

    @OnlyIn(Dist.CLIENT)
    public static void playbackStop(BlockPos pos){
        SUSTAINED_SOUNDS.computeIfPresent(pos.immutable(), (p, sound) -> {
            if(sound.getChannel() != null && !sound.getChannel().stopped())
                Minecraft.getInstance().getSoundManager().stop(sound);
            if(sound.getParticle() != null && sound.getParticle().isAlive()) sound.getParticle().remove();
            return null;
        });
    }

    static class SubtickThread implements ThreadFactory{

        @Override
        public Thread newThread(@NotNull Runnable r) {
            Thread thread = new Thread(r);
            thread.setName("NBM Subtick Thread");
            return thread;
        }
    }
}
