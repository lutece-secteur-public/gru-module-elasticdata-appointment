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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fr.paris.lutece.plugins.appointment.web.dto.AppointmentFormDTO;
import fr.paris.lutece.plugins.elasticdata.business.DataSource;
import fr.paris.lutece.plugins.elasticdata.business.IndexerAction;
import fr.paris.lutece.plugins.elasticdata.modules.appointment.service.AppointmentIndexLog.Operation;
import fr.paris.lutece.plugins.libraryelastic.util.ElasticClientException;
import fr.paris.lutece.util.httpaccess.InvalidResponseStatus;

/**
 * An update of the index that fails stays in the queue, and is done again
 */
public class PendingIndexActionsTest
{
    private static final int FORM = 7;
    private static final int APPOINTMENT = 42;
    private static final String HISTORY_KEY = PendingIndexActions.key( PendingIndexActions.HISTORY, APPOINTMENT );
    private static final String KEY = PendingIndexActions.key( PendingIndexActions.FORM, FORM );

    private final MemoryQueue _queue = new MemoryQueue( );
    private final FakeIndex _index = new FakeIndex( );
    private PendingIndexActions.Queue _previousQueue;
    private IndexingSlotService.FormSlotsIndex _previousIndex;
    private IntPredicate _previousExists;
    private Runnable _previousWakeUp;

    /** The table, with its unique key */
    static class MemoryQueue implements PendingIndexActions.Queue
    {
        private final Map<String, IndexerAction> _map = new LinkedHashMap<>( );
        private int _nLastId;
        private boolean _bBroken;
        private boolean _bRefuses;
        private int _nListFailures;
        private int _nLists;

        @Override
        public IndexerAction find( String strKey )
        {
            check( );
            return _map.get( strKey );
        }

        @Override
        public boolean add( String strKey )
        {
            check( );
            if ( _bRefuses )
            {
                return false;
            }
            IndexerAction action = new IndexerAction( );
            action.setId( ++_nLastId );
            action.setIdResource( strKey );
            return _map.putIfAbsent( strKey, action ) == null;
        }

        @Override
        public void remove( int nIdAction )
        {
            check( );
            _map.values( ).removeIf( action -> action.getId( ) == nIdAction );
        }

        @Override
        public List<IndexerAction> list( )
        {
            check( );
            _nLists++;
            if ( _nListFailures > 0 )
            {
                _nListFailures--;
                throw new IllegalStateException( "not now" );
            }
            return new ArrayList<>( _map.values( ) );
        }

        /** The next readings of the list fail */
        void failLists( int nFailures )
        {
            _nListFailures = nFailures;
        }

        /** @return how many times the whole queue was read */
        int getListCount( )
        {
            return _nLists;
        }

        void setBroken( boolean bBroken )
        {
            _bBroken = bBroken;
        }

        private void check( )
        {
            if ( _bBroken )
            {
                throw new IllegalStateException( "no table" );
            }
        }
    }

    /** Elasticsearch */
    private static class FakeIndex implements IndexingSlotService.FormSlotsIndex
    {
        private final List<String> _listCalls = new ArrayList<>( );
        private boolean _bDown;
        private Runnable _during = ( ) -> { };

        @Override
        public AppointmentFormDTO readForm( int nIdForm )
        {
            return form( );
        }

        @Override
        public void reindex( DataSource dataSource, AppointmentFormDTO form, StringBuilder logs ) throws ElasticClientException
        {
            call( "write " + form.getIdForm( ) );
        }

        @Override
        public void deleteSlots( DataSource dataSource, int nIdForm ) throws ElasticClientException
        {
            call( "delete " + nIdForm );
        }

        private void call( String strCall ) throws ElasticClientException
        {
            _listCalls.add( strCall );
            _during.run( );
            if ( _bDown )
            {
                throw new ElasticClientException( "down", new ConnectException( "down" ) );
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
        AppointmentIndexLog.answered( Operation.SLOT_WRITE );
    }

    @AfterEach
    void restoreServices( )
    {
        AppointmentIndexLog.answered( Operation.SLOT_WRITE );
        AppointmentIndexLog.answered( Operation.SLOT_REMOVAL );
        PendingIndexActions._queue = _previousQueue;
        IndexingSlotService._formSlotsIndex = _previousIndex;
        IndexingSlotService._formExists = _previousExists;
        AppointmentIndexLog._wakeUp = _previousWakeUp;
    }

    private static AppointmentFormDTO form( )
    {
        AppointmentFormDTO form = new AppointmentFormDTO( );
        form.setIdForm( FORM );
        return form;
    }

    private static void change( )
    {
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.indexForm( null, form( ) ), KEY );
    }

    /** the replay of the real service, without the database of the forms */
    private static class Replay extends AppointmentIndexReplayService
    {
        @Override
        void index( String [ ] key, IndexerAction action )
        {
            if ( IndexingSlotService._formExists.test( FORM ) )
            {
                IndexingSlotService.indexForm( null, form( ) );
            }
            else
            {
                super.index( key, action );
            }
        }
    }

    @Test
    void anUpdateThatSucceedsLeavesNothing( )
    {
        change( );
        assertEquals( List.of( "write 7" ), _index._listCalls );
        assertTrue( _queue._map.isEmpty( ) );
        assertEquals( "No pending update", new Replay( ).replay( ) );
    }

    @Test
    void anUpdateMissedDuringAnOutageIsDoneAgain( )
    {
        _index._bDown = true;
        change( );
        change( );
        assertEquals( 1, _index._listCalls.size( ), "Elasticsearch is not called again at once" );
        assertEquals( 1, _queue._map.size( ), "one action by form" );
        assertEquals( "0 update(s) done, 1 failed, 1 pending", new Replay( ).replay( ) );

        _index._bDown = false;
        assertEquals( "1 update(s) done, 0 failed, 0 pending", new Replay( ).replay( ) );
        assertTrue( _queue._map.isEmpty( ) );
    }

    @Test
    void aRequestReceivedDuringTheIndexingStays( )
    {
        // from another instance, after the data were read
        _index._during = ( ) -> {
            _index._during = ( ) -> { };
            PendingIndexActions.record( KEY );
        };
        change( );
        assertEquals( 1, _queue._map.size( ) );
        new Replay( ).replay( );
        assertTrue( _queue._map.isEmpty( ) );
        assertEquals( 2, _index._listCalls.size( ) );
    }

    @Test
    void theSlotsOfAFormRemovedDuringTheOutageAreDeleted( )
    {
        _index._bDown = true;
        change( );
        _index._bDown = false;
        IndexingSlotService._formExists = nIdForm -> false;
        new Replay( ).replay( );
        assertEquals( "delete 7", _index._listCalls.get( _index._listCalls.size( ) - 1 ) );
        assertTrue( _queue._map.isEmpty( ) );
    }

    @Test
    void theIndexingGoesOnWithoutTheQueue( )
    {
        _queue._bBroken = true;
        change( );
        assertEquals( List.of( "write 7" ), _index._listCalls );
    }

    @Test
    void anUpdateThatCannotBeQueuedIsLogged( )
    {
        List<String> listLines = new ArrayList<>( );
        org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger( PendingIndexActions.class );
        AbstractAppender appender = new AbstractAppender( "PendingIndexActionsTest", null, null, true, Property.EMPTY_ARRAY )
        {
            @Override
            public void append( LogEvent event )
            {
                listLines.add( event.getLevel( ) + " " + event.getMessage( ).getFormattedMessage( ) );
            }
        };
        appender.start( );
        logger.addAppender( appender );
        _queue._bRefuses = true;
        try
        {
            change( );
        }
        finally
        {
            logger.removeAppender( appender );
            appender.stop( );
        }
        assertEquals( List.of( "write 7" ), _index._listCalls, "the update is done all the same" );
        assertEquals( 1, listLines.stream( ).filter( line -> line.startsWith( "ERROR" ) && line.contains( "is not in the queue" ) ).count( ), "" + listLines );
    }

    @Test
    void anUnreadableActionIsRemoved( )
    {
        _queue.add( "form:abc" );
        _queue.add( "range:7" );
        _queue.add( "slot" );
        new AppointmentIndexReplayService( ).replay( );
        assertTrue( _queue._map.isEmpty( ) );
    }

    @Test
    void anErrorDoesNotReachTheActionOfTheUser( )
    {
        PendingIndexActions.recordAndIndex( ( ) -> {
            throw new IllegalStateException( "no appointment" );
        }, KEY );
        assertEquals( 1, _queue._map.size( ), "the update stays in the queue" );
    }

    @Test
    void aRemovalIsNotTriedTwiceDuringAnOutage( )
    {
        _index._bDown = true;
        IndexingSlotService.deleteSlotsForm( null, FORM );
        assertEquals( 1, _index._listCalls.size( ) );
    }

    @Test
    void aMissingDocumentIsAlreadyRemoved( )
    {
        assertTrue( IndexingAppointmentService.isDocumentMissing( refusal( 404, "{\"_id\":\"1\",\"result\":\"not_found\"}" ) ) );
        assertFalse( IndexingAppointmentService.isDocumentMissing( refusal( 404, "not here" ) ) );
        assertFalse( IndexingAppointmentService.isDocumentMissing( refusal( 403, null ) ) );
        assertFalse( IndexingAppointmentService.isDocumentMissing( new ElasticClientException( "down", new ConnectException( "down" ) ) ) );
    }

    private static ElasticClientException refusal( int nStatus, String strBody )
    {
        return new ElasticClientException( "refused", new InvalidResponseStatus( "refused", nStatus, strBody, null ) );
    }

    @Test
    void anUpdateAloneIsDoneOnce( )
    {
        int [ ] wakeUps = countWakeUps( );
        PendingIndexActions.record( HISTORY_KEY );
        PendingIndexActions.doneVersions( PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( APPOINTMENT ) ) );
        assertTrue( _queue._map.isEmpty( ) );
        assertEquals( 0, wakeUps [0] );
    }

    @Test
    void theLateWriteOfAnotherInstanceIsDoneAgain( )
    {
        int [ ] wakeUps = countWakeUps( );
        PendingIndexActions.record( HISTORY_KEY );
        Map<String, Integer> slow = PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( APPOINTMENT ) );
        // the other instance has newer data and writes them first
        PendingIndexActions.record( HISTORY_KEY );
        PendingIndexActions.doneVersions( PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( APPOINTMENT ) ) );
        assertTrue( _queue._map.isEmpty( ) );

        PendingIndexActions.doneVersions( slow );
        assertTrue( _queue._map.containsKey( HISTORY_KEY ) );
        assertEquals( 1, wakeUps [0] );
    }

    @Test
    void aLateWriteDuringANewerOneIsDoneAgain( )
    {
        PendingIndexActions.record( HISTORY_KEY );
        Map<String, Integer> slow = PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( APPOINTMENT ) );
        PendingIndexActions.record( HISTORY_KEY );
        Map<String, Integer> newer = PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( APPOINTMENT ) );
        // the old data are written after the new ones, before the end of the newer update
        PendingIndexActions.doneVersions( slow );
        PendingIndexActions.doneVersions( newer );
        assertTrue( _queue._map.containsKey( HISTORY_KEY ) );
    }

    @Test
    void theAppointmentAndItsHistoryAreTheSameDocument( )
    {
        String strAppointmentKey = PendingIndexActions.key( PendingIndexActions.APPOINTMENT, APPOINTMENT );
        PendingIndexActions.record( strAppointmentKey );
        Map<String, Integer> slow = PendingIndexActions.beginVersions( PendingIndexActions.APPOINTMENT, List.of( APPOINTMENT ) );
        PendingIndexActions.record( HISTORY_KEY );
        PendingIndexActions.doneVersions( PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( APPOINTMENT ) ) );
        PendingIndexActions.doneVersions( slow );
        assertTrue( _queue._map.containsKey( strAppointmentKey ) );
    }

    @Test
    void anIndexingWithoutActionAlsoHasAVersion( )
    {
        // the action was removed by the daemon of another instance
        Map<String, Integer> slow = PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( APPOINTMENT ) );
        PendingIndexActions.record( HISTORY_KEY );
        PendingIndexActions.doneVersions( PendingIndexActions.beginVersions( PendingIndexActions.HISTORY, List.of( APPOINTMENT ) ) );
        PendingIndexActions.doneVersions( slow );
        assertTrue( _queue._map.containsKey( HISTORY_KEY ) );
    }

    private static int [ ] countWakeUps( )
    {
        int [ ] wakeUps = new int [ 1];
        AppointmentIndexLog._wakeUp = ( ) -> wakeUps [0]++;
        return wakeUps;
    }

    @Test
    void anUnknownActionIsRemoved( )
    {
        _queue.add( "other:1" );
        new AppointmentIndexReplayService( ).replay( );
        assertTrue( _queue._map.isEmpty( ) );
        assertFalse( AppointmentIndexLog.isOutage( ) );
    }
}
