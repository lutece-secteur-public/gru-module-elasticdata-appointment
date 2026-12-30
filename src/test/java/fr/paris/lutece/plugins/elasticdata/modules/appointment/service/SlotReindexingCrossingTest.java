/*
 * Copyright (c) 2002-2021, City of Paris
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 *  1. Redistributions of source code must retain the above copyright notice
 *     and the following disclaimer.
 *
 *  2. Redistributions in binary form must reproduce the above copyright notice
 *     and the following disclaimer in the documentation and/or other materials
 *     provided with the distribution.
 *
 *  3. Neither the name of 'Mairie de Paris' nor 'Lutece' nor the names of its
 *     contributors may be used to endorse or promote products derived from
 *     this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 *
 * License 1.0
 */
package fr.paris.lutece.plugins.elasticdata.modules.appointment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ConnectException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.IntPredicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;

import fr.paris.lutece.plugins.appointment.web.dto.AppointmentFormDTO;
import fr.paris.lutece.plugins.elasticdata.business.AbstractDataObject;
import fr.paris.lutece.plugins.elasticdata.business.DataObject;
import fr.paris.lutece.plugins.elasticdata.business.DataSource;
import fr.paris.lutece.plugins.elasticdata.business.IndexerAction;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.service.AppointmentIndexLog.Operation;
import fr.paris.lutece.plugins.libraryelastic.util.ElasticClientException;
import fr.paris.lutece.util.httpaccess.InvalidResponseStatus;

/**
 * A slot changes while the slots of its form are indexed again : the index ends with the values of the database
 */
public class SlotReindexingCrossingTest
{
    private static final int FORM = 1;
    private static final int SLOT = 10;
    private static final LocalDate DAY = LocalDate.of( 2026, 12, 30 );
    private static final LocalDate NEXT_DAY = DAY.plusDays( 1 );
    private static final int MAX_RUNS = 5;

    private final PendingIndexActionsTest.MemoryQueue _queue = new PendingIndexActionsTest.MemoryQueue( );
    /** The places left of each slot, in the database and in the index */
    private final Map<Integer, Integer> _database = new TreeMap<>( );
    private final Map<Integer, Integer> _elastic = new TreeMap<>( );
    private final FakeIndex _index = new FakeIndex( );
    private int _nWakeUps;

    private PendingIndexActions.Queue _previousQueue;
    private IndexingSlotService.FormSlotsIndex _previousIndex;
    private IntPredicate _previousExists;
    private Runnable _previousWakeUp;

    /** The document of a slot */
    private static class SlotDocument extends AbstractDataObject
    {
        private final int _nIdSlot;
        private final int _nPlaces;

        SlotDocument( int nIdSlot, int nPlaces )
        {
            _nIdSlot = nIdSlot;
            _nPlaces = nPlaces;
        }
    }

    /** Reads the slots in the database, then writes them in the index. All the slots are those of the form, at each date. */
    private class FakeIndex implements IndexingSlotService.FormSlotsIndex
    {
        private final List<String> _listReindexings = new ArrayList<>( );
        private Runnable _afterFormRead;
        private Runnable _afterSlotRead;
        private Runnable _beforeSlotWrite;
        private boolean _bDown;
        /** The slot that Elasticsearch refuses, the one that cannot be read, and the number of writes of slots */
        private int _nRefusedSlot;
        private int _nUnreadableSlot;
        private int _nSlotWrites;
        private int _nNotJsonSlot;
        /** The HTTP status of the answer to the reindexing of the form, 0 when it is accepted */
        private int _nFormStatus;
        private boolean _bRefusesAll;
        private int _nMaxDepth;

        @Override
        public AppointmentFormDTO readForm( int nIdForm )
        {
            return form( );
        }

        @Override
        public void reindex( DataSource dataSource, AppointmentFormDTO form, StringBuilder logs ) throws ElasticClientException
        {
            replace( "form" );
        }

        @Override
        public void reindexRange( DataSource dataSource, AppointmentFormDTO form, LocalDate startingDate, LocalDate endingDate, StringBuilder logs )
                throws ElasticClientException
        {
            replace( "range" );
        }

        private void replace( String strWhat ) throws ElasticClientException
        {
            _listReindexings.add( strWhat );
            Map<Integer, Integer> read = new TreeMap<>( _database );
            Runnable afterRead = _afterFormRead;
            _afterFormRead = null;
            run( afterRead );
            check( );
            if ( _nFormStatus > 0 )
            {
                throw new ElasticClientException( "refused", new InvalidResponseStatus( "refused", _nFormStatus, "", null ) );
            }
            _elastic.clear( );
            _elastic.putAll( read );
        }

        @Override
        public void deleteSlots( DataSource dataSource, int nIdForm ) throws ElasticClientException
        {
            check( );
            _elastic.clear( );
        }

        @Override
        public List<DataObject> readSlots( List<Integer> listIdSlot, Map<Integer, Integer> mapIdForm )
        {
            List<DataObject> listObjects = new ArrayList<>( );
            for ( Integer nIdSlot : listIdSlot )
            {
                if ( nIdSlot == _nUnreadableSlot )
                {
                    throw new IllegalStateException( "unreadable" );
                }
                if ( _database.containsKey( nIdSlot ) )
                {
                    mapIdForm.put( nIdSlot, FORM );
                    listObjects.add( new SlotDocument( nIdSlot, _database.get( nIdSlot ) ) );
                }
            }
            Runnable afterRead = _afterSlotRead;
            _afterSlotRead = null;
            run( afterRead );
            return listObjects;
        }

        @Override
        public void writeSlots( DataSource dataSource, List<DataObject> listObjects ) throws ElasticClientException
        {
            Runnable beforeWrite = _beforeSlotWrite;
            _beforeSlotWrite = null;
            run( beforeWrite );
            _nSlotWrites++;
            check( );
            if ( _bRefusesAll )
            {
                _nMaxDepth = Math.max( _nMaxDepth, Thread.currentThread( ).getStackTrace( ).length );
            }
            if ( hasSlot( listObjects, _nNotJsonSlot ) )
            {
                // as library-elastic does, before the call
                throw new ElasticClientException( "not written", new JsonProcessingException( "not written" )
                {
                } );
            }
            if ( _bRefusesAll || hasSlot( listObjects, _nRefusedSlot ) )
            {
                // one error for the whole request
                throw new ElasticClientException( "refused", null );
            }
            listObjects.forEach( object -> _elastic.put( ( (SlotDocument) object )._nIdSlot, ( (SlotDocument) object )._nPlaces ) );
        }

        private boolean hasSlot( List<DataObject> listObjects, int nIdSlot )
        {
            return listObjects.stream( ).anyMatch( object -> ( (SlotDocument) object )._nIdSlot == nIdSlot );
        }

        private void check( ) throws ElasticClientException
        {
            if ( _bDown )
            {
                throw new ElasticClientException( "down", new ConnectException( "down" ) );
            }
        }

        private void run( Runnable step )
        {
            if ( step != null )
            {
                step.run( );
            }
        }
    }

    /** The replay of the real service, without the database of the forms */
    private static class Replay extends AppointmentIndexReplayService
    {
        @Override
        void index( String [ ] key, IndexerAction action )
        {
            if ( PendingIndexActions.SLOT.equals( key [0] ) )
            {
                IndexingSlotService.indexSlot( Integer.parseInt( key [1] ), null );
            }
            else
                if ( !IndexingSlotService._formExists.test( FORM ) )
                {
                    super.index( key, action );
                }
                else
                    if ( PendingIndexActions.RANGE.equals( key [0] ) )
                    {
                        IndexingSlotService.indexFormByDateRange( null, form( ), LocalDate.parse( key [2] ), LocalDate.parse( key [3] ) );
                    }
                    else
                    {
                        IndexingSlotService.indexForm( null, form( ) );
                    }
        }
    }

    @BeforeEach
    void replaceServices( )
    {
        _previousQueue = PendingIndexActions._queue;
        _previousIndex = IndexingSlotService._formSlotsIndex;
        _previousExists = IndexingSlotService._formExists;
        _previousWakeUp = AppointmentIndexLog._wakeUp;
        PendingIndexActions._queue = _queue;
        IndexingSlotService._formSlotsIndex = _index;
        IndexingSlotService._formExists = nIdForm -> true;
        AppointmentIndexLog._wakeUp = ( ) -> { };
        endOutage( );
        AppointmentIndexLog._wakeUp = ( ) -> _nWakeUps++;
        _database.put( SLOT, 1 );
    }

    @AfterEach
    void restoreServices( )
    {
        AppointmentIndexLog._wakeUp = ( ) -> { };
        endOutage( );
        PendingIndexActions._queue = _previousQueue;
        IndexingSlotService._formSlotsIndex = _previousIndex;
        IndexingSlotService._formExists = _previousExists;
        AppointmentIndexLog._wakeUp = _previousWakeUp;
    }

    private static void endOutage( )
    {
        AppointmentIndexLog.answered( Operation.SLOT_WRITE );
        AppointmentIndexLog.answered( Operation.SLOT_REMOVAL );
    }

    private static AppointmentFormDTO form( )
    {
        AppointmentFormDTO form = new AppointmentFormDTO( );
        form.setIdForm( FORM );
        return form;
    }

    private static void changeForm( )
    {
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.indexForm( null, form( ) ), formKey( ) );
    }

    private static void changeRange( LocalDate startingDate, LocalDate endingDate )
    {
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.indexFormByDateRange( null, form( ), startingDate, endingDate ),
                PendingIndexActions.key( PendingIndexActions.RANGE, FORM, startingDate, endingDate ) );
    }

    private void book( int nIdSlot )
    {
        _database.put( nIdSlot, 0 );
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.indexSlot( nIdSlot, null ), slotKey( nIdSlot ) );
    }

    private static String formKey( )
    {
        return PendingIndexActions.key( PendingIndexActions.FORM, FORM );
    }

    private static String slotKey( int nIdSlot )
    {
        return PendingIndexActions.key( PendingIndexActions.SLOT, nIdSlot );
    }

    private boolean isQueued( String strKey )
    {
        return _queue.list( ).stream( ).anyMatch( action -> strKey.equals( action.getIdResource( ) ) );
    }

    /** Runs the daemon each time it is woken up, then checks that the index is right and that nothing is left */
    private void assertIndexRight( )
    {
        int nRuns = 0;
        while ( _nWakeUps > 0 )
        {
            _nWakeUps = 0;
            new Replay( ).replay( );
            nRuns++;
            assertTrue( nRuns <= MAX_RUNS, "the daemon wakes itself up without end" );
        }
        assertEquals( _database, _elastic );
        assertTrue( _queue.list( ).isEmpty( ), "" + _queue.list( ).size( ) + " action(s) left" );
    }

    @Test
    void aReservationDuringTheReindexingOfTheForm( )
    {
        _index._afterFormRead = ( ) -> book( SLOT );
        changeForm( );
        assertIndexRight( );
        assertEquals( List.of( "form" ), _index._listReindexings );
    }

    @Test
    void aReservationDuringTheReindexingOfARange( )
    {
        _index._afterFormRead = ( ) -> book( SLOT );
        changeRange( DAY, DAY );
        assertIndexRight( );
        assertEquals( List.of( "range" ), _index._listReindexings );
    }

    @Test
    void aReservationWhenTheActionOfTheReindexingWasRemovedByAnotherInstance( )
    {
        // the indexing starts without an action
        _index._afterFormRead = ( ) -> book( SLOT );
        IndexingSlotService.indexForm( null, form( ) );
        assertIndexRight( );
    }

    @Test
    void aSlotWrittenAfterTheEndOfTheReindexing( )
    {
        // the form changes the slot after its reading, and is indexed before the write of the slot
        _index._afterSlotRead = ( ) -> {
            _database.put( SLOT, 5 );
            PendingIndexActions.record( formKey( ) );
        };
        _index._beforeSlotWrite = ( ) -> IndexingSlotService.indexForm( null, form( ) );
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.indexSlot( SLOT, null ), slotKey( SLOT ) );
        assertIndexRight( );
    }

    @Test
    void manyReservationsDoNotIndexTheFormAgain( )
    {
        for ( int i = 0; i < 100; i++ )
        {
            _database.put( SLOT + i, 1 );
        }
        _index._afterFormRead = ( ) -> {
            for ( int i = 0; i < 100; i++ )
            {
                book( SLOT + i );
            }
        };
        changeForm( );
        assertIndexRight( );
        assertEquals( List.of( "form" ), _index._listReindexings );
    }

    @Test
    void theLateReindexingOfAnotherInstanceIsDoneAgain( )
    {
        // the other instance has newer data, writes them first and removes its action
        _index._afterFormRead = ( ) -> {
            _database.put( SLOT, 5 );
            PendingIndexActions.record( formKey( ) );
            _elastic.put( SLOT, 5 );
            _queue.remove( _queue.find( formKey( ) ).getId( ) );
        };
        changeForm( );
        assertIndexRight( );
    }

    @Test
    void theFormIndexedTwiceAtTheSameTimeOnAnInstance( )
    {
        _index._afterFormRead = ( ) -> {
            _database.put( SLOT, 5 );
            changeForm( );
        };
        changeForm( );
        assertIndexRight( );
        assertEquals( List.of( "form", "form" ), _index._listReindexings );
    }

    @Test
    void aNewerRangeDuringTheReindexingOfTheForm( )
    {
        _index._afterFormRead = ( ) -> {
            _database.put( SLOT, 5 );
            changeRange( DAY, DAY );
        };
        changeForm( );
        assertIndexRight( );
    }

    @Test
    void aNewerFormDuringTheReindexingOfARange( )
    {
        _index._afterFormRead = ( ) -> {
            _database.put( SLOT, 5 );
            changeForm( );
        };
        changeRange( DAY, DAY );
        assertIndexRight( );
    }

    @Test
    void aNewerRangeDuringTheReindexingOfAnotherRange( )
    {
        _index._afterFormRead = ( ) -> {
            _database.put( SLOT, 5 );
            changeRange( DAY, NEXT_DAY );
        };
        changeRange( DAY, DAY );
        assertIndexRight( );
    }

    @Test
    void theSlotsOfARemovedFormDoNotComeBack( )
    {
        _index._afterFormRead = ( ) -> {
            book( SLOT );
            _database.clear( );
            IndexingSlotService._formExists = nIdForm -> false;
            PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.deleteSlotsForm( null, FORM ), formKey( ) );
        };
        changeForm( );
        assertIndexRight( );
        assertTrue( _elastic.isEmpty( ) );
    }

    @Test
    void theRangesOfARemovedFormLeaveTheQueue( )
    {
        _elastic.put( SLOT, 1 );
        _database.clear( );
        PendingIndexActions.record( PendingIndexActions.key( PendingIndexActions.RANGE, FORM, DAY, DAY ) );
        PendingIndexActions.record( PendingIndexActions.key( PendingIndexActions.RANGE, FORM, DAY, NEXT_DAY ) );
        IndexingSlotService._formExists = nIdForm -> false;
        new Replay( ).replay( );
        assertIndexRight( );
    }

    @Test
    void theIndexingGoesOnWithoutTheQueue( )
    {
        _queue.setBroken( true );
        changeForm( );
        book( SLOT );
        changeRange( DAY, DAY );
        assertEquals( _database, _elastic );
        assertEquals( List.of( "form", "range" ), _index._listReindexings );
        assertEquals( 0, _nWakeUps );
    }

    @Test
    void aSlotStaysInTheQueueWhenTheReindexingsCannotBeRead( )
    {
        _index._afterFormRead = ( ) -> {
            // before and after the write of the slot
            _queue.failLists( 2 );
            book( SLOT );
        };
        changeForm( );
        assertIndexRight( );
        assertEquals( List.of( "form" ), _index._listReindexings );
    }

    @Test
    void aFailedReadingWithoutReindexingOnlyWritesTheSlotAgain( )
    {
        _queue.failLists( 1 );
        book( SLOT );
        assertTrue( isQueued( slotKey( SLOT ) ) );
        assertEquals( 1, _nWakeUps );
        assertIndexRight( );
    }

    /** Fills the queue as an outage does */
    private void recordSlots( int nCount )
    {
        for ( int i = 0; i < nCount; i++ )
        {
            _database.put( SLOT + i, 0 );
            PendingIndexActions.record( slotKey( SLOT + i ) );
        }
    }

    @Test
    void theDaemonReadsTheQueueByBatchesOfSlots( )
    {
        recordSlots( 1000 );
        int nBefore = _queue.getListCount( );
        assertEquals( "1000 update(s) done, 0 failed, 0 pending", new Replay( ).replay( ) );
        int nReadings = _queue.getListCount( ) - nBefore;
        // two for each batch of 100, one at the start of the run and one at its end
        assertEquals( 22, nReadings );
        assertEquals( 10, _index._nSlotWrites );
        assertIndexRight( );
    }

    @Test
    void aRefusedSlotDoesNotKeepTheOthersOfItsBatch( )
    {
        recordSlots( 100 );
        _index._nRefusedSlot = SLOT + 50;
        assertEquals( "99 update(s) done, 1 failed, 1 pending", new Replay( ).replay( ) );
        assertTrue( isQueued( slotKey( SLOT + 50 ) ) );
        assertEquals( 101, _index._nSlotWrites, "the batch, then each slot once" );
        assertEquals( 0, _nWakeUps );
    }

    @Test
    void anUnreadableSlotDoesNotKeepTheOthersOfItsBatch( )
    {
        recordSlots( 100 );
        _index._nUnreadableSlot = SLOT + 50;
        assertEquals( "99 update(s) done, 1 failed, 1 pending", new Replay( ).replay( ) );
        assertTrue( isQueued( slotKey( SLOT + 50 ) ) );
    }

    @Test
    void aBatchIsNotDoneSlotBySlotDuringAnOutage( )
    {
        recordSlots( 250 );
        _index._bDown = true;
        assertEquals( "0 update(s) done, 1 failed, 250 pending", new Replay( ).replay( ) );
        assertEquals( 1, _index._nSlotWrites, "each call would wait for its timeout" );
    }

    @Test
    void anOutageBetweenTwoBatchesStopsTheRun( )
    {
        recordSlots( 250 );
        // the first batch is written, Elasticsearch stops before the second one
        _index._beforeSlotWrite = ( ) -> _index._beforeSlotWrite = ( ) -> _index._bDown = true;
        String strLogs = new Replay( ).replay( );
        int nWritten = _elastic.size( );
        assertTrue( nWritten == 100 || nWritten == 50, "one batch : " + nWritten );
        assertEquals( nWritten + " update(s) done, 1 failed, " + ( 250 - nWritten ) + " pending", strLogs );
        assertEquals( 2, _index._nSlotWrites, "the third batch is not tried" );

        _index._bDown = false;
        new Replay( ).replay( );
        assertIndexRight( );
    }

    @Test
    void theDaemonLeavesItsBatchesToTheNextRunWhenSlotsAreBeingIndexed( )
    {
        List<String> listLogs = new ArrayList<>( );
        // the daemon runs while an event writes another slot
        _index._beforeSlotWrite = ( ) -> {
            recordSlots( 3000 );
            listLogs.add( new Replay( ).replay( ) );
            assertEquals( 0, _nWakeUps, "the daemon does not turn while it waits" );
        };
        book( SLOT + 5000 );
        assertEquals( List.of( "0 update(s) done, 0 failed, 3001 pending" ), listLogs );
        assertEquals( 1, _index._nSlotWrites, "the event only does its own slot" );
        assertEquals( 1, _nWakeUps, "the daemon is woken up when the event ends" );
        assertIndexRight( );
        assertEquals( 31, _index._nSlotWrites );
    }

    @Test
    void manyRefusedSlotsReceivedDuringAnIndexing( )
    {
        // the slots received meanwhile are done by batches : one nested call for each refusal is far from the limit of the stack
        _index._bRefusesAll = true;
        _index._beforeSlotWrite = ( ) -> {
            for ( int i = 1; i <= 5000; i++ )
            {
                book( SLOT + i );
            }
        };
        book( SLOT );
        assertEquals( 5001, _queue.list( ).size( ), "all of them stay in the queue" );
        assertTrue( _index._nSlotWrites < 160, "requests : " + _index._nSlotWrites );
        assertTrue( _index._nMaxDepth < 1000, "depth of the stack : " + _index._nMaxDepth );
    }

    @Test
    void theDaemonIsWokenUpAfterTheLastSlotReceivedMeanwhile( )
    {
        List<Integer> listWritesAtWakeUp = new ArrayList<>( );
        AppointmentIndexLog._wakeUp = ( ) -> listWritesAtWakeUp.add( _index._nSlotWrites );
        // each refusal releases the lock
        _index._bRefusesAll = true;
        _index._beforeSlotWrite = ( ) -> {
            for ( int i = 1; i <= 20; i++ )
            {
                book( SLOT + i );
            }
            new Replay( ).replay( );
        };
        book( SLOT );
        assertEquals( List.of( 21 ), listWritesAtWakeUp, "one wake-up, after the 21 slots" );
    }

    @Test
    void theQueueInMemoryEmptiedByAnotherThread( )
    {
        Queue<Integer> previous = IndexingSlotService._queueSlotToIndex;
        IndexingSlotService._queueSlotToIndex = new ConcurrentLinkedQueue<>( )
        {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean isEmpty( )
            {
                // the other thread takes the last slot just after
                return false;
            }
        };
        try
        {
            IndexingSlotService.indexSlot( SLOT, null );
        }
        finally
        {
            IndexingSlotService._queueSlotToIndex = previous;
        }
        assertEquals( _database, _elastic );
    }

    @Test
    void aRefusedReindexingDoesNotMakeTheDaemonTurn( )
    {
        // 413 : refused, 504 : seen as an outage. The slots of the form are written at each run, and stay in the queue.
        for ( int nStatus : new int [ ] { 413, 504 } )
        {
            _index._nFormStatus = nStatus;
            PendingIndexActions.record( formKey( ) );
            recordSlots( 3 );
            _nWakeUps = 0;
            for ( int i = 0; i < 20; i++ )
            {
                // the order of the updates is random
                new Replay( ).replay( );
            }
            assertEquals( 0, _nWakeUps, "status " + nStatus );
            assertTrue( isQueued( slotKey( SLOT ) ) );
        }
        _index._nFormStatus = 0;
        new Replay( ).replay( );
        assertIndexRight( );
    }

    /** Runs the daemon and returns the lines of a class at a level */
    private List<String> linesOfRuns( Class<?> clazz, String strLevel, int nRuns )
    {
        List<String> listLines = new ArrayList<>( );
        Logger logger = (Logger) LogManager.getLogger( clazz );
        AbstractAppender appender = new AbstractAppender( "SlotReindexingCrossingTest", null, null, true, Property.EMPTY_ARRAY )
        {
            @Override
            public void append( LogEvent event )
            {
                if ( strLevel.equals( event.getLevel( ).name( ) ) )
                {
                    listLines.add( event.getMessage( ).getFormattedMessage( ) );
                }
            }
        };
        appender.start( );
        logger.addAppender( appender );
        try
        {
            for ( int i = 0; i < nRuns; i++ )
            {
                new Replay( ).replay( );
            }
        }
        finally
        {
            logger.removeAppender( appender );
            appender.stop( );
        }
        return listLines;
    }

    /** A run without failure ends the errors of the other tests */
    private void endErrors( )
    {
        _index._nNotJsonSlot = 0;
        recordSlots( 3 );
        new Replay( ).replay( );
        assertTrue( _queue.list( ).isEmpty( ) );
    }

    @Test
    void aSlotThatAlwaysFailsIsWrittenOnceInTheLog( )
    {
        for ( int i = 0; i < 2; i++ )
        {
            endErrors( );
            recordSlots( 3 );
            _index._nNotJsonSlot = SLOT + 1;
            List<String> listLines = linesOfRuns( AppointmentIndexLog.class, "ERROR", 2 );
            assertEquals( 1, listLines.size( ), "" + listLines );
            assertTrue( listLines.get( 0 ).contains( "slot " + ( SLOT + 1 ) ), "" + listLines );
        }
        endErrors( );
    }

    @Test
    void aBatchThatFailsIsWrittenOnceInTheLog( )
    {
        endErrors( );
        recordSlots( 3 );
        PendingIndexActions.record( slotKey( SLOT + 1 ) );
        _index._nNotJsonSlot = SLOT + 1;
        List<String> listLines = linesOfRuns( AppointmentIndexReplayService.class, "WARN", 1 );
        recordSlots( 3 );
        listLines.addAll( linesOfRuns( AppointmentIndexReplayService.class, "WARN", 1 ) );
        listLines.removeIf( line -> !line.contains( "batch" ) );
        assertEquals( 1, listLines.size( ), "" + listLines );
        assertTrue( listLines.get( 0 ).contains( "batch of 3 slots" ), "" + listLines );
        assertTrue( listLines.get( 0 ).contains( "Exception" ), "the reason : " + listLines );
        endErrors( );
    }

    @Test
    void aSlotThatCannotBeWrittenInJsonIsNotAnOutage( )
    {
        recordSlots( 3 );
        _index._nNotJsonSlot = SLOT + 1;
        assertEquals( "2 update(s) done, 1 failed, 1 pending", new Replay( ).replay( ) );
        assertTrue( isQueued( slotKey( SLOT + 1 ) ) );
        assertFalse( AppointmentIndexLog.isOutage( ) );
        assertFalse( AppointmentIndexLog.isPaused( ) );
    }

    @Test
    void aBatchKeepsTheSlotsOfAFormBeingIndexed( )
    {
        PendingIndexActions.record( formKey( ) );
        recordSlots( 150 );
        _nWakeUps = 1;
        assertIndexRight( );
        assertEquals( List.of( "form" ), _index._listReindexings );
    }

    @Test
    void aSlotDoesNotWaitForAFormWithALongerId( )
    {
        _queue.add( PendingIndexActions.key( PendingIndexActions.FORM, 12 ) );
        _queue.add( PendingIndexActions.key( PendingIndexActions.RANGE, 12, DAY, DAY ) );
        book( SLOT );
        assertFalse( isQueued( slotKey( SLOT ) ) );
        assertEquals( 0, _nWakeUps );
    }

    @Test
    void aSlotKeptForAReindexingDoesNotWakeUpTheDaemon( )
    {
        PendingIndexActions.record( formKey( ) );
        book( SLOT );
        assertEquals( Map.of( SLOT, 0 ), _elastic, "the slot is written at once" );
        assertTrue( isQueued( slotKey( SLOT ) ) );
        assertEquals( 0, _nWakeUps );
    }

    @Test
    void theSlotsKeptDuringAnOutageAreDoneAfterTheForm( )
    {
        _index._bDown = true;
        changeForm( );
        book( SLOT );
        new Replay( ).replay( );
        assertTrue( isQueued( formKey( ) ) );
        assertTrue( isQueued( slotKey( SLOT ) ) );
        assertEquals( 0, _nWakeUps, "nothing to do before Elasticsearch answers" );

        _index._bDown = false;
        new Replay( ).replay( );
        assertIndexRight( );
    }
}
